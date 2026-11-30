import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
    id("org.graalvm.buildtools.native") version "1.1.20"
}

group = "com.discounteer"
version = "0.1.0"

val ktorVersion = "3.6.2"
val kotestVersion = "6.2.7"

// Bytecode targets Java 21 whichever JDK runs the build (JDK 21 for the JVM image, GraalVM 25 for native),
// so no toolchain download is needed.
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

application {
    mainClass.set("com.discounteer.MainKt")
}

dependencies {
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-cio:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-server-compression:$ktorVersion")
    implementation("io.ktor:ktor-server-default-headers:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    implementation("org.postgresql:postgresql:42.7.15")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.eclipse.angus:angus-mail:2.0.5")
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("org.slf4j:slf4j-simple:2.0.20")

    testImplementation("io.kotest:kotest-runner-junit5:$kotestVersion")
    testImplementation("io.kotest:kotest-assertions-core:$kotestVersion")
    testImplementation("io.kotest:kotest-property:$kotestVersion")
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("com.icegreen:greenmail:2.1.15")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.13.4")
}

tasks.test {
    useJUnitPlatform()
    // DB-backed specs run only when DISCOUNTEER_TEST_DATABASE_URL is set; see README.
    environment("DISCOUNTEER_TEST_DATABASE_URL", System.getenv("DISCOUNTEER_TEST_DATABASE_URL") ?: "")
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Copy the built SvelteKit SPA (web/build) into the jar as classpath resources under /web.
val webDist = layout.projectDirectory.dir("web/build")
tasks.processResources {
    from(webDist) { into("web") }
}

// kotlinx.serialization finds a class's generated serializer through reflection (Companion.serializer() /
// $serializer.INSTANCE). Native images strip that unless declared, so declare it for every @Serializable
// class found in the compiled output. Runs on every build; nothing to maintain by hand.
val serializationNativeConfig = layout.buildDirectory.dir("generated/native-serialization")
val generateSerializationNativeConfig by tasks.registering {
    dependsOn(tasks.named("compileKotlin"))
    val classesDirs = sourceSets["main"].output.classesDirs
    val outDir = serializationNativeConfig
    inputs.files(classesDirs)
    outputs.dir(outDir)
    doLast {
        val names = classesDirs.files.filter { it.exists() }.flatMap { root ->
            root.walkTopDown().filter { it.name.endsWith("\$\$serializer.class") }
                .map { it.relativeTo(root).path.removeSuffix("\$\$serializer.class").replace(File.separatorChar, '.') }
                .toList()
        }.sorted()
        val entries = names.flatMap { c ->
            listOf(
                """{"name":"$c","fields":[{"name":"Companion"}],"allDeclaredMethods":true}""",
                """{"name":"$c${'$'}Companion","allDeclaredMethods":true}""",
                """{"name":"$c${'$'}${'$'}serializer","fields":[{"name":"INSTANCE"}],"allDeclaredMethods":true}""",
            )
        }
        val f = outDir.get().file("META-INF/native-image/com.discounteer/serialization/reflect-config.json").asFile
        f.parentFile.mkdirs()
        f.writeText(entries.joinToString(",\n", "[\n", "\n]\n"))
        logger.lifecycle("Native serialization config: ${names.size} classes")
    }
}
sourceSets["main"].resources.srcDir(serializationNativeConfig)
tasks.processResources { dependsOn(generateSerializationNativeConfig) }

graalvmNative {
    // Use the GraalVM that is JAVA_HOME/GRAALVM_HOME (e.g. in the Docker build) instead of toolchain lookup.
    toolchainDetection.set(false)
    metadataRepository { enabled.set(true) }
    binaries {
        named("main") {
            imageName.set("discounteer")
            mainClass.set("com.discounteer.MainKt")
            buildArgs.addAll(
                "--no-fallback",
                "--enable-url-protocols=http,https",
                "-H:+AddAllCharsets",
                "-H:+ReportExceptionStackTraces",
                "--gc=serial",
                "-R:MaxHeapSize=96m",
            )
        }
    }
    agent {
        defaultMode.set("standard")
    }
}

// Local playground: a fake IMAP/SMTP server preloaded with sample newsletters (see DemoMailServer.kt).
tasks.register<JavaExec>("demoMailServer") {
    group = "application"
    description = "Runs a throwaway IMAP/SMTP server with sample newsletters on ports 3143/3025."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.discounteer.DemoMailServerKt")
}
