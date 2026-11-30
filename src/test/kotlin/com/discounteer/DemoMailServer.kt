package com.discounteer

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.Properties

/**
 * A throwaway IMAP (3143) + SMTP (3025) server preloaded with sample newsletters from fictional shops,
 * for trying Discounteer without a real mailbox:
 *
 *   ./gradlew demoMailServer
 *
 * Then add a mailbox in the UI: server 127.0.0.1 (or host.docker.internal from Docker), IMAP port 3143,
 * security None, username/password demo@discounteer.test / demo; SMTP port 3025, security None.
 * Round-ups sent to any address are accepted and printed here.
 */
fun main() {
    val green = GreenMail(arrayOf(ServerSetup(3143, "0.0.0.0", "imap"), ServerSetup(3025, "0.0.0.0", "smtp")))
    green.start()
    val user = green.setUser("demo@discounteer.test", "demo@discounteer.test", "demo")
    val junk = green.managers.imapHostManager.createMailbox(user, "Junk")
    val session = Session.getInstance(Properties())
    val now = Instant.now()
    val day = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH).withZone(ZoneId.systemDefault())
    val weekday = DateTimeFormatter.ofPattern("EEEE", Locale.ENGLISH).withZone(ZoneId.systemDefault())

    fun msg(id: String, fromName: String, from: String, subject: String, ageHours: Long, body: String): MimeMessage =
        MimeMessage(session).apply {
            setFrom(InternetAddress(from, fromName))
            setRecipients(Message.RecipientType.TO, "demo@discounteer.test")
            setSubject(subject, "UTF-8")
            sentDate = Date.from(now.minus(Duration.ofHours(ageHours)))
            val domain = from.substringAfter('@')
            setHeader("List-Unsubscribe", "<https://$domain/unsubscribe?u=demo>")
            setHeader("List-Id", "<news.$domain>")
            setContent(
                """<html><body style="font-family:Georgia,serif;max-width:600px;margin:auto">
                   <div style="padding:16px;background:#f4f4f4"><b>$fromName</b></div>
                   <div style="padding:16px">$body</div>
                   <div style="padding:16px;font-size:12px;color:#777">You're receiving this because you signed up at $domain.
                   <a href="https://$domain/preferences">Manage preferences</a> | <a href="https://$domain/unsubscribe?u=demo">Unsubscribe</a></div>
                   </body></html>""",
                "text/html; charset=UTF-8",
            )
            saveChanges()
            setHeader("Message-ID", "<demo-$id@$domain>")
        }

    val inbox = listOf(
        msg("1", "Kettle & Crumb Coffee", "hello@kettlecrumb.example", "Welcome to the club ☕ here's 15% off", 3,
            """<h1>Thanks for subscribing!</h1><p>As a welcome gift, take 15% off your first bag of beans.</p>
               <p>Use code <span style="border:2px dashed #333;padding:6px 10px;letter-spacing:2px">WELCOME15</span> at checkout.</p>
               <p>Valid until ${day.format(now.plus(Duration.ofDays(14)))}.</p><p><a href="https://kettlecrumb.example/shop">Shop coffee</a></p>"""),
        msg("2", "Bramble & Fern Tea Co", "news@brambleandfern.example", "Subscribers only: early access to our winter sale", 7,
            """<p>Before anyone else: our winter sale opens to subscribers today. Up to 40% off loose-leaf teas and teaware.</p>
               <p>Early access ends ${weekday.format(now.plus(Duration.ofDays(3)))}. <a href="https://brambleandfern.example/sale">Browse the sale</a></p>"""),
        msg("3", "Piper Shoes", "vip@pipershoes.example", "A birthday treat, just for you", 20,
            """<p>Happy birthday! Here's ${'$'}20 off any pair, on us.</p><p>Your unique code: <b>PIPR-7KQ2-X9LM</b> (single-use).</p>
               <p>Expires in 7 days. <a href="https://pipershoes.example/new">Find your next pair</a></p>"""),
        msg("4", "Lumen Home", "offers@lumenhome.example", "Black Friday: 30% off sitewide", 26,
            """<p>Our biggest sale of the year: 30% off sitewide, no code needed. In stores and online.</p>
               <p>Ends Monday. <a href="https://lumenhome.example/black-friday">Shop now</a></p>"""),
        msg("5", "Harbour Books", "members@harbourbooks.example", "Members: spend ${'$'}50, get a ${'$'}10 gift card", 30,
            """<p>As a thank you to our members, spend ${'$'}50 this week and receive a ${'$'}10 e-gift card.</p>
               <p>Members only, ends ${weekday.format(now.plus(Duration.ofDays(5)))}. <a href="https://harbourbooks.example/members">See the offer</a></p>"""),
        msg("6", "Orbit Electronics", "deals@orbit.example", "Two codes inside ⚡", 40,
            """<p>Exclusive to our email list this weekend:</p><p>Take 10% off headphones with code HEAR10</p>
               <p>Spend over ${'$'}300? Get ${'$'}50 off with code ORBIT50X. Both expire ${day.format(now.plus(Duration.ofDays(2)))}.</p>
               <p><a href="https://orbit.example/audio">Shop audio</a></p>"""),
        msg("7", "Saltbush Skincare", "hello@saltbush.example", "Notes from the studio", 50,
            """<p>This month we visited the farms that grow our native botanicals. Read the journal for the full story.</p>
               <p><a href="https://saltbush.example/journal">Read the journal</a></p>"""),
        msg("8", "Pantry Box", "orders@pantrybox.example", "Your order #48213 has shipped", 52,
            """<p>Good news, your box is on its way. Tracking number PB48213AU.</p><p>Use code THANKS5 on your next order.</p>"""),
        msg("9", "Fieldnote Stationery", "list@fieldnote.example", "Please confirm your subscription", 1,
            """<p>One more step: confirm your email address to start receiving our newsletter (and your welcome gift).</p>
               <p><a href="https://fieldnote.example/confirm?token=abc123">Confirm subscription</a></p>"""),
    )
    inbox.forEach { user.deliver(it) }
    junk.appendMessage(
        msg("10", "Wildroot Outdoor", "crew@wildroot.example", "Your VIP code is inside", 10,
            """<p>You've unlocked VIP access. Get 25% off all tents with code CAMP25VIP.</p><p>Ends tonight. <a href="https://wildroot.example/tents">Shop tents</a></p>"""),
        Flags(), Date.from(now.minus(Duration.ofHours(10))),
    )

    println("Demo mail server running. IMAP 127.0.0.1:3143, SMTP 127.0.0.1:3025, user demo@discounteer.test / demo")
    println("Loaded ${inbox.size} inbox messages and 1 message in Junk. Press Ctrl+C to stop.")
    var seen = 0
    while (true) {
        Thread.sleep(2000)
        val received = green.receivedMessages.filter { m -> m.allRecipients?.none { it.toString() == "demo@discounteer.test" } ?: true }
        received.drop(seen).forEach { println("Round-up delivered to ${it.allRecipients?.joinToString()}: ${it.subject}") }
        seen = received.size
    }
}
