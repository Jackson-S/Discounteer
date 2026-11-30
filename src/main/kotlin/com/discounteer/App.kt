package com.discounteer

import com.discounteer.db.Db
import com.discounteer.engage.EngagementWorker
import com.discounteer.engage.Fetcher
import com.discounteer.engage.UrlGuard
import com.discounteer.mail.ImapPoller
import com.discounteer.repo.AccountRepo
import com.discounteer.repo.DealRepo
import com.discounteer.repo.EmailRepo
import com.discounteer.repo.EngagementRepo
import com.discounteer.repo.RoundupRepo
import com.discounteer.repo.SenderRepo
import com.discounteer.repo.SessionRepo
import com.discounteer.repo.SettingsRepo
import com.discounteer.repo.UserRepo
import com.discounteer.security.SecretBox
import com.discounteer.service.AppSettings
import com.discounteer.service.DealService
import com.discounteer.service.IngestService
import com.discounteer.service.LlmService
import com.discounteer.service.RoundupService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Wires repositories, services and background workers together. */
class App(
    val config: Config,
    val db: Db,
    /** Lets tests point OAuth providers at a fake server. */
    oauthProviderOverride: (com.discounteer.mail.OAuthProvider) -> com.discounteer.mail.OAuthProvider = { it },
) {
    val secrets = SecretBox(config.appSecret)
    val users = UserRepo(db)
    val sessions = SessionRepo(db)
    val settingsRepo = SettingsRepo(db)
    val accounts = AccountRepo(db)
    val senders = SenderRepo(db)
    val emails = EmailRepo(db, com.discounteer.security.EmailCipher(config.appSecret))
    val deals = DealRepo(db)
    val engagement = EngagementRepo(db)
    val roundups = RoundupRepo(db)
    val oauthStates = com.discounteer.repo.OAuthStateRepo(db)

    val settings = AppSettings(settingsRepo, secrets, config.jevUrl)
    val dealService = DealService(db, deals, emails)
    val ingest = IngestService(db, config, senders, emails, deals, engagement)
    val oauth = com.discounteer.mail.OAuthService(accounts, oauthStates, secrets, config.publicUrl, { settings.oauthClient(it.id) }, oauthProviderOverride)
    val mailAuth = com.discounteer.mail.MailAuth(secrets, oauth)
    val poller = ImapPoller(accounts, users, emails, ingest, mailAuth)
    val fetcher = Fetcher(UrlGuard(config.allowPrivateNetworkFetch))
    val engagementWorker = EngagementWorker(config, engagement, emails, senders, users, fetcher)
    val llm = LlmService(settings, emails, users, dealService)
    val jev = com.discounteer.service.JevService(settings, deals, emails)
    val ozbRepo = com.discounteer.ozb.OzbRepo(db)
    val ozb = com.discounteer.ozb.OzbService(settingsRepo, ozbRepo)
    val roundup = RoundupService(config, roundups, deals, users, accounts, mailAuth, ozbRepo)

    private val log = LoggerFactory.getLogger(App::class.java)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(4)
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val pollLocks = ConcurrentHashMap<Long, Mutex>()

    suspend fun pollAccount(accountId: Long): ImapPoller.Result? {
        val account = accounts.byId(accountId) ?: return null
        val lock = pollLocks.computeIfAbsent(accountId) { Mutex() }
        return lock.withLock { withContext(io) { poller.poll(account) } }
    }

    fun startWorkers() {
        loop("imap-poll", config.pollIntervalSeconds.seconds, initialDelay = 5.seconds) {
            for (a in accounts.listEnabled()) runCatching { pollAccount(a.id) }
        }
        loop("engagement", 15.seconds, initialDelay = 20.seconds) {
            do { val n = engagementWorker.runDue(10) } while (n > 0)
        }
        loop("llm-backfill", 1.minutes, initialDelay = 30.seconds) {
            do { val n = llm.runBatch(20) } while (n > 0)
        }
        loop("jev", 30.seconds, initialDelay = 25.seconds) {
            do { val n = jev.runBatch(50) } while (n > 0)
        }
        loop("ozbargain", 1.minutes, initialDelay = 45.seconds) { ozb.refreshIfDue() }
        loop("roundup", 1.minutes, initialDelay = 40.seconds) { roundup.runDue() }
        loop("maintenance", 6.hours, initialDelay = 2.minutes) {
            sessions.deleteExpired()
            engagement.pruneOld()
            ozb.prune()
            val pruned = emails.pruneBodies()
            if (pruned > 0) log.info("Pruned bodies of {} old emails", pruned)
        }
    }

    private fun loop(name: String, every: Duration, initialDelay: Duration, body: suspend () -> Unit) {
        scope.launch {
            delay(initialDelay)
            while (isActive) {
                try { body() } catch (e: Exception) { log.warn("Worker {} failed: {}", name, e.toString()) }
                delay(every)
            }
        }
    }

    /** Runs [block] on the worker pool without waiting for it (e.g. an OzBargain history lookup after saving a watch). */
    fun background(name: String, block: () -> Unit) {
        scope.launch { try { block() } catch (e: Exception) { log.warn("{} failed: {}", name, e.toString()) } }
    }

    fun stop() = scope.cancel()
}
