/*
 * Copyright 2008-present MongoDB, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import org.cyclonedx.gradle.CycloneDxTask

buildscript {
    repositories {
        mavenCentral()
    }
}

plugins {
    idea
    `java-library`
    `maven-publish`
    signing
    checkstyle
    id("com.github.gmazzo.buildconfig") version "3.0.3"
    id("com.github.spotbugs") version "4.8.0"
    id("com.diffplug.spotless") version "5.17.1"
    id("com.github.johnrengelman.shadow") version "6.1.0"
    id("io.github.gradle-nexus.publish-plugin") version "2.0.0"
    id("org.cyclonedx.bom") version "1.7.3"
}

group = "org.mongodb.kafka"
version = "3.2.0"
description = "The official MongoDB Apache Kafka Connect Connector."

repositories {
    mavenCentral()
    maven("https://packages.confluent.io/maven/")
    maven("https://jitpack.io")
}

extra.apply {
    set("mongodbDriverVersion", "[5.17,5.17.99]")
    set("kafkaVersion", "3.9.2")
    set("avroVersion", "1.12.1")
}

val mongoAndAvroDependencies: Configuration by configurations.creating

dependencies {
    // TODO: Remove this override once Checkstyle updates its doxia-core dependency.
    // Use commons-lang3 3.18.0 to fix CVE-2025-48924 (KAFKA-460).
    constraints {
        add("checkstyle", "org.apache.commons:commons-lang3:3.18.0") {
            because("CVE-2025-48924: Uncontrolled Recursion vulnerability in Apache Commons Lang")
        }
    }

    // TODO: Remove this override once Checkstyle updates its doxia-core dependency.
    // Use plexus-utils 3.6.1 to fix CVE-2025-67030 (KAFKA-478).
    // checkstyle -> doxia-core -> plexus-utils. doxia-core 1.12.0 pulls in plexus-utils 3.3.0,
    // which has a directory traversal vulnerability in Expand.extractFile.
    // Note: This only affects the checkstyle static analysis tool, not the connector runtime.
    constraints {
        add("checkstyle", "org.codehaus.plexus:plexus-utils:3.6.1") {
            because("CVE-2025-67030: Directory traversal in plexus-utils Expand.extractFile")
        }
    }

    // TODO: Remove this override once Checkstyle updates its httpcore5 and httpclient5 dependencies.
    // Use httpcore5 5.4.3 and httpclient5 5.6.3 to fix CVE-2026-54399 (KAFKA-495) and CVE-2026-64607 (KAFKA-498).
    // checkstyle -> Saxon-HE -> xmlresolver -> httpclient5 -> httpcore5. httpcore5 5.1.3 has a
    // denial of service vulnerability via excessive HTTP headers, and httpclient5 5.1.3 has a
    // denial of service vulnerability due to a connection leak.
    // Note: This only affects the checkstyle static analysis tool, not the connector runtime.
    constraints {
        add("checkstyle", "org.apache.httpcomponents.core5:httpcore5:5.4.3") {
            because("CVE-2026-54399: Denial of Service via excessive HTTP headers")
        }
        add("checkstyle", "org.apache.httpcomponents.client5:httpclient5:5.6.3") {
            because("CVE-2026-64607: Denial of Service due to connection leak")
        }
    }

    constraints {
        add("checkstyle", "org.apache.httpcomponents:httpcore:4.4.16") {
            because("CVE-2026-54399: Denial of Service via unbounded HTTP header/line length")
        }
    }

    constraints {
        add("checkstyle", "com.google.guava:guava:33.7.2-jre") {
            because("CVE-2026-102554: deserialization triggers uncontrolled memory allocation")
        }
    }

    // TODO: Remove this override once SpotBugs updates its log4j dependencies.
    // Use log4j 2.26.1 to fix CVE-2026-34480 (KAFKA-479) and CVE-2026-49844 (KAFKA-496).
    // spotbugs 4.9.8 -> log4j-core 2.25.2. log4j-core <=2.25.3 has an XmlLayout character sanitization vulnerability,
    // and log4j-api <=2.25.4 has malformed JSON output due to improper encoding.
    // Note: This only affects the spotbugs static analysis tool, not the connector runtime.
    constraints {
        add("spotbugs", "org.apache.logging.log4j:log4j-core:2.26.1") {
            because("CVE-2026-34480: Log4j XmlLayout fails to sanitize XML 1.0 forbidden characters")
        }
        add("spotbugs", "org.apache.logging.log4j:log4j-api:2.26.1") {
            because("CVE-2026-49844: Log4j API malformed JSON output due to improper encoding")
        }
    }

    // TODO: Remove this override once Avro updates its jackson-core dependency.
    // Use jackson-core 2.21.8 to fix:
    //      GHSA-72hv-8253-57qq (KAFKA-474)
    //      GHSA-j3rv-43j4-c7qm and GHSA-rmj7-2vxq-3g9f (KAFKA-484)
    //      GHSA-5jmj-h7xm-6q6v / CVE-2026-54515 (KAFKA-485)
    //      CVE-2026-89407, CVE-2026-89425, CVE-2026-91776, and CVE-2026-91777 (KAFKA-493)
    //      CVE-2026-110879 (KAFKA-522)
    // avro -> jackson-core. Avro 1.12.1 uses a vulnerable version of jackson-core.
    // The jackson-core constraint pulls in the matching jackson-bom, which also aligns
    // jackson-databind (the artifact carrying CVE-2026-54515, CVE-2026-91776, CVE-2026-91777
    // and CVE-2026-110879) to the same version.
    constraints {
        implementation("com.fasterxml.jackson.core:jackson-core:2.21.8") {
            because("""
                GHSA-72hv-8253-57qq: Number Length Constraint Bypass in Async Parser DoS vulnerability;
                GHSA-j3rv-43j4-c7qm: PolymorphicTypeValidator bypass via generic type parameters allows arbitrary class instantiation;
                GHSA-rmj7-2vxq-3g9f: Array subtype allowlist bypass in BasicPolymorphicTypeValidator;
                GHSA-5jmj-h7xm-6q6v / CVE-2026-54515: per-property @JsonIgnoreProperties exclusion undone by
                case-insensitive property handling allows mass-assignment-style writes (jackson-databind);
                CVE-2026-89407: Inefficient Regular Expression Complexity in FasterXML jackson-core;
                CVE-2026-89425: Denial of Service via unbounded StringBuilder growth in jackson-core;
                CVE-2026-91776: Denial of Service via unbounded cache growth in TypeDeserializerBase (jackson-databind);
                CVE-2026-91777: Forward-reference completion for @JsonIdentityInfo object IDs (jackson-databind);
                CVE-2026-110879: PolymorphicTypeValidator bypass via generic type arguments and array element
                types allows arbitrary class instantiation, an incomplete fix for CVE-2026-54512 (jackson-databind)
            """.trim())
        }
        add("mongoAndAvroDependencies", "com.fasterxml.jackson.core:jackson-core:2.21.8") {
            because("""
                GHSA-72hv-8253-57qq: Number Length Constraint Bypass in Async Parser DoS vulnerability;
                GHSA-j3rv-43j4-c7qm: PolymorphicTypeValidator bypass via generic type parameters allows arbitrary class instantiation;
                GHSA-rmj7-2vxq-3g9f: Array subtype allowlist bypass in BasicPolymorphicTypeValidator;
                GHSA-5jmj-h7xm-6q6v / CVE-2026-54515: per-property @JsonIgnoreProperties exclusion undone by
                case-insensitive property handling allows mass-assignment-style writes (jackson-databind);
                CVE-2026-89407: Inefficient Regular Expression Complexity in FasterXML jackson-core;
                CVE-2026-89425: Denial of Service via unbounded StringBuilder growth in jackson-core;
                CVE-2026-91776: Denial of Service via unbounded cache growth in TypeDeserializerBase (jackson-databind);
                CVE-2026-91777: Forward-reference completion for @JsonIdentityInfo object IDs (jackson-databind);
                CVE-2026-110879: PolymorphicTypeValidator bypass via generic type arguments and array element
                types allows arbitrary class instantiation, an incomplete fix for CVE-2026-54512 (jackson-databind)
            """.trim())
        }
    }

    // TODO: Remove this override once Kafka updates the dependency.
    // Use lz4-java 1.11.4 to fix CVE-2025-12183 (KAFKA-458), CVE-2025-66566,
    // CVE-2026-59949 / GHSA-xx22-p4ch-683r (KAFKA-486), GHSA-343h-94h5-c4wr,
    // GHSA-gm45-99xc-r7wv, and GHSA-mcr4-qmvw-px4g.
    // kafka-clients 3.9.2 ships at.yawk.lz4:lz4-java:1.10.1, and the schema-registry test
    // dependencies still pull org.lz4:lz4-java:1.8.0 transitively via kafka-clients:7.9.1-ccs.
    // Note: This only affects our declared dependencies. Deployed connectors get lz4-java from Kafka Connect.
    // org.lz4:lz4-java:1.10.2 is a relocation POM that redirects to at.yawk.lz4:lz4-java, so we use that directly.
    // The org.lz4:lz4-java module is excluded from all configurations because at.yawk.lz4:lz4-java
    // declares it provides the same capability, so Gradle fails when both are on a classpath.
    configurations.all {
        exclude(group = "org.lz4", module = "lz4-java")
    }
    implementation("at.yawk.lz4:lz4-java:1.11.4")

    // TODO: Remove this override once Kafka updates the dependency.
    // Use zstd-jni 1.5.7-14 to fix CVE-2026-87823, CVE-2026-89046, CVE-2026-87824,
    // CVE-2026-87825, CVE-2026-87877, CVE-2026-90560, CVE-2026-87795, and CVE-2026-89045 (KAFKA-509).
    // kafka-clients 3.9.2 ships zstd-jni 1.5.6-4, whose direct-ByteBuffer frame-size native methods
    // perform 32-bit signed bounds checks, allowing out-of-bounds memory reads via negative or
    // overflowing offsets.
    constraints {
        implementation("com.github.luben:zstd-jni:1.5.7-14") {
            because("CVE-2026-87823 and related: out-of-bounds memory reads in zstd-jni")
        }
    }

    constraints {
        implementation("org.xerial.snappy:snappy-java:1.1.10.12") {
            because("CVE-2026-90559: out-of-bounds write in Snappy.uncompress(ByteBuffer, ByteBuffer)")
        }
    }

    implementation("org.apache.kafka:connect-api:${project.extra["kafkaVersion"]}")
    implementation("org.mongodb:mongodb-driver-sync:${project.extra["mongodbDriverVersion"]}")
    implementation("org.mongodb:mongodb-crypt:${project.extra["mongodbDriverVersion"]}")
    implementation("org.apache.avro:avro:${project.extra["avroVersion"]}")

    mongoAndAvroDependencies("org.mongodb:mongodb-driver-sync:${project.extra["mongodbDriverVersion"]}")
    mongoAndAvroDependencies("org.mongodb:mongodb-crypt:${project.extra["mongodbDriverVersion"]}")
    mongoAndAvroDependencies("org.apache.avro:avro:${project.extra["avroVersion"]}")

    // Unit Tests
    testImplementation(platform("org.junit:junit-bom:5.8.1"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.junit.platform:junit-platform-runner")
    testImplementation("org.apiguardian:apiguardian-api:1.1.2")
    testImplementation("org.hamcrest:hamcrest:2.2")
    testImplementation("org.mockito:mockito-junit-jupiter:4.0.0")

    // Integration Tests
    testImplementation("org.apache.curator:curator-test:5.8.0")
    testImplementation("com.github.jcustenborder.kafka.connect:connect-utils:0.6.167")
    testImplementation(platform("io.confluent:kafka-schema-registry-parent:7.9.1"))
    testImplementation("com.google.guava:guava:32.0.0-jre")
    testImplementation("io.confluent:kafka-schema-registry")
    testImplementation("io.confluent:kafka-connect-avro-converter")
    testImplementation("org.apache.kafka:connect-runtime:${project.extra["kafkaVersion"]}")
    testImplementation("org.apache.kafka:kafka-clients:${project.extra["kafkaVersion"]}:test")
    testImplementation("org.apache.kafka:kafka-streams:${project.extra["kafkaVersion"]}")
    testImplementation("org.apache.kafka:kafka-streams:${project.extra["kafkaVersion"]}:test")
    testImplementation("org.apache.kafka:kafka-server-common:${project.extra["kafkaVersion"]}:test")
    testImplementation("org.apache.kafka:kafka_2.13::test")
    // We are using kafka stream's EmbeddedKafkaCluster test utility instead of creating our own.
    // This test utility doesn't have io/netty/handler/ssl/SslContext on its own so we have to add
    // this dependency ourselves.
    testImplementation("io.netty:netty-handler:4.1.118.Final")
    // This lets us output logs for the integration tests which is required for tests that capture
    // logs to verify functionality.
    testImplementation("org.slf4j:slf4j-reload4j:2.0.13")
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.release.set(8)
}

val defaultJdkVersion = 17
java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(defaultJdkVersion))
    }
}

/*
 * Generated files
 */
val gitVersion: String by lazy {
    findProperty("connectorVersion") as String? ?: run {
        val describeStdOut = ByteArrayOutputStream()
        exec {
            commandLine = listOf("git", "describe", "--tags", "--always", "--dirty")
            standardOutput = describeStdOut
        }
        describeStdOut.toString().substring(1).trim()
    }
}

val gitDiffNameOnly: String by lazy {
    val describeStdOut = ByteArrayOutputStream()
    exec {
        commandLine = listOf("git", "diff", "--name-only")
        standardOutput = describeStdOut
    }
    describeStdOut.toString().replaceIndent(" - ")
}

buildConfig {
    className("Versions")
    packageName("com.mongodb.kafka.connect")
    useJavaOutput()
    buildConfigField("String", "NAME", "\"mongo-kafka\"")
    buildConfigField("String", "VERSION", provider { "\"${gitVersion}\"" })
}

/*
 * Testing
 */

sourceSets.create("integrationTest") {
    java.srcDir("src/integrationTest/java")
    compileClasspath += sourceSets["main"].output + configurations["testRuntimeClasspath"]
    runtimeClasspath += output + compileClasspath + sourceSets["test"].runtimeClasspath
}

tasks.create("integrationTest", Test::class.java) {
    description = "Runs the integration tests"
    group = "verification"
    testClassesDirs = sourceSets["integrationTest"].output.classesDirs
    classpath = sourceSets["integrationTest"].runtimeClasspath
    outputs.upToDateWhen { false }
    mustRunAfter("test")
}

tasks.withType<Test> {
    tasks.getByName("check").dependsOn(this)
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }

    val javaVersion: Int = (project.findProperty("javaVersion") as String? ?: defaultJdkVersion.toString()).toInt()
    logger.info("Running tests using JDK$javaVersion")
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(javaVersion))
    })

    systemProperties(mapOf("org.mongodb.test.uri" to System.getProperty("org.mongodb.test.uri", "")))

    val jdkHome = project.findProperty("jdkHome") as String?
    jdkHome.let {
        val javaExecutablesPath = File(jdkHome, "bin/java")
        if (javaExecutablesPath.exists()) {
            executable = javaExecutablesPath.absolutePath
        }
    }

    addTestListener(object : TestListener {
        override fun beforeTest(testDescriptor: TestDescriptor?) {}
        override fun beforeSuite(suite: TestDescriptor?) {}
        override fun afterTest(testDescriptor: TestDescriptor?, result: TestResult?) {}
        override fun afterSuite(d: TestDescriptor?, r: TestResult?) {
            if (d != null && r != null && d.parent == null) {
                val resultsSummary = """Tests summary:
                    | ${r.testCount} tests,
                    | ${r.successfulTestCount} succeeded,
                    | ${r.failedTestCount} failed,
                    | ${r.skippedTestCount} skipped""".trimMargin().replace("\n", "")

                val border = "=".repeat(resultsSummary.length)
                logger.lifecycle("\n$border")
                logger.lifecycle("Test result: ${r.resultType}")
                logger.lifecycle(resultsSummary)
                logger.lifecycle("${border}\n")
            }
        }
    })
}

/*
 * Code checking
 */
checkstyle {
    toolVersion = "10.25.0"
}

spotbugs {
    toolVersion.set("4.9.8")
    excludeFilter.set(project.file("config/spotbugs-exclude.xml"))
    showProgress.set(true)
    setReportLevel("high")
    setEffort("max")
}

tasks.withType<com.github.spotbugs.snom.SpotBugsTask> {
    enabled = baseName.equals("main")
    reports.maybeCreate("html").isEnabled = !project.hasProperty("xmlReports.enabled")
    reports.maybeCreate("xml").isEnabled = project.hasProperty("xmlReports.enabled")
}

// Spotless is used to lint and reformat source files.
spotless {
    java {
        googleJavaFormat("1.12.0")
        importOrder("java", "io", "org", "org.bson", "com.mongodb", "com.mongodb.kafka", "")
        removeUnusedImports() // removes any unused imports
        trimTrailingWhitespace()
        endWithNewline()
        indentWithSpaces()
    }

    kotlinGradle {
        ktlint("0.31.0")
        trimTrailingWhitespace()
        indentWithSpaces()
        endWithNewline()
    }

    format("extraneous") {
        target("*.xml", "*.yml", "*.md")
        trimTrailingWhitespace()
        indentWithSpaces()
        endWithNewline()
    }
}

// Configure CycloneDX SBOM generation
tasks.named<CycloneDxTask>("cyclonedxBom") {
    // Exclude test configurations from the SBOM (only include production dependencies)
    setSkipConfigs(
        listOf(
            "testRuntime",
            "testRuntimeClasspath",
            "testCompile",
            "testCompileClasspath",
            "testImplementation"
        )
    )
    setProjectType("application")
    setSchemaVersion("1.5")
    setOutputName("sbom")
    setDestination(project.file("build"))
}

tasks.named("compileJava") {
    dependsOn(":spotlessApply")
}

/*
 * ShadowJar
 */
tasks.register<ShadowJar>("confluentJar") {
    archiveClassifier.set("confluent")
    from(mongoAndAvroDependencies, sourceSets.main.get().output)
}

tasks.register<ShadowJar>("allJar") {
    archiveClassifier.set("all")
    from(mongoAndAvroDependencies, sourceSets.main.get().output)
}

tasks.withType<ShadowJar> {
    archiveAppendix.set("connect")
    doLast {
        val fatJar = archiveFile.get().asFile
        val fatJarSize = "%.4f".format(fatJar.length().toDouble() / (1_000 * 1_000))
        println("FatJar: ${fatJar.path} ($fatJarSize MB)")
    }

    // Disable the default shadowJar task
    tasks.named("shadowJar").configure {
        enabled = false
    }
}

/*
 * Publishing
 */
tasks.register<Jar>("sourcesJar") {
    description = "Create the sources jar"
    from(sourceSets.main.get().allSource)
    archiveClassifier.set("sources")
}

tasks.register<Jar>("javadocJar") {
    description = "Create the Javadoc jar"
    from(tasks.javadoc)
    archiveClassifier.set("javadoc")
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            artifactId = "mongo-kafka-connect"
            from(components["java"])
            artifact(tasks["sourcesJar"])
            artifact(tasks["javadocJar"])
            artifact(tasks["confluentJar"])
            artifact(tasks["allJar"])

            pom {
                name.set(project.name)
                description.set(project.description)
                url.set("http://www.mongodb.org")
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
                developers {
                    developer {
                        id.set("Various")
                        organization.set("MongoDB")
                    }
                    developer {
                        id.set("Hans-Peter Grahsl")
                    }
                }
                scm {
                    connection.set("scm:https://github.com/mongodb/mongo-kafka.git")
                    developerConnection.set("scm:git@github.com:mongodb/mongo-kafka.git")
                    url.set("https://github.com/mongodb/mongo-kafka")
                }
            }
        }
    }
}

nexusPublishing {
    repositories {
        sonatype {
            val nexusUsername: String? by project
            val nexusPassword: String? by project
            username.set(nexusUsername ?: "")
            password.set(nexusPassword ?: "")

            // central portal URLs
            nexusUrl.set(uri("https://ossrh-staging-api.central.sonatype.com/service/local/"))
            snapshotRepositoryUrl.set(uri("https://central.sonatype.com/repository/maven-snapshots/"))
        }
    }

    connectTimeout.set(Duration.ofMinutes(5))
    clientTimeout.set(Duration.ofMinutes(30))

    transitionCheckOptions {
        // Maven Central can take a long time on its compliance checks.
        // Set the timeout for waiting for the repository to close to a comfortable 50 minutes.
        maxRetries.set(300)
        delayBetween.set(Duration.ofSeconds(10))
    }
}

signing {
    val signingKey: String? by project
    val signingPassword: String? by project
    useInMemoryPgpKeys(signingKey, signingPassword)
    sign(publishing.publications["mavenJava"])
}

tasks.javadoc {
    if (JavaVersion.current().isJava9Compatible) {
        (options as StandardJavadocDocletOptions).addBooleanOption("html5", true)
    }
}

tasks.register("publishSnapshots") {
    group = "publishing"
    description = "Publishes snapshots to Sonatype"
    if (version.toString().endsWith("-SNAPSHOT")) {
        dependsOn(tasks.withType<PublishToMavenRepository>())
    }
}

tasks.register("publishArchives") {
    group = "publishing"
    description = "Publishes a release and uploads to Sonatype / Maven Central"

    doFirst {
        if (gitVersion != version) {
            val cause = """
                | Version mismatch:
                | =================
                |
                | $version != $gitVersion
                |
                | Modified Files:
                |$gitDiffNameOnly
                |
                | The project version does not match the git tag.
                |""".trimMargin()
            throw GradleException(cause)
        } else {
            println("Publishing: ${project.name} : $gitVersion")
        }
    }

    if (gitVersion == version) {
        dependsOn(tasks.withType<PublishToMavenRepository>())
    }
}

// Confluent Archive
val releaseDate by extra(DateTimeFormatter.ISO_LOCAL_DATE.format(LocalDateTime.now()))
val archiveFilename = "mongodb-kafka-connect-mongodb"
tasks.register<Copy>("prepareConfluentArchive") {
    group = "Confluent"
    description = "Prepares the Confluent Archive ready for the hub"
    dependsOn("confluentJar")

    val baseDir = "$archiveFilename-${project.version}"
    from("config/archive/manifest.json") {
        expand(project.properties)
        destinationDir = file("$buildDir/confluentArchive/$baseDir")
    }

    from("config/archive/assets") {
        into("assets")
    }

    from("config") {
        include(listOf("MongoSinkConnector.properties", "MongoSourceConnector.properties"))
        into("etc")
    }

    from("$buildDir/libs") {
        include(listOf("${project.name}-connect-${project.version}-confluent.jar"))
        into("lib")
    }

    from(".") {
        include(listOf("README.md", "LICENSE.txt"))
        into("doc")
    }
}

tasks.register<Zip>("createConfluentArchive") {
    group = "Confluent"
    description = "Creates the Confluent Archive zipfile to be uploaded to the Confluent Hub"
    dependsOn("prepareConfluentArchive")
    from(files("$buildDir/confluentArchive"))
    archiveBaseName.set("")
    archiveAppendix.set(archiveFilename)
    archiveVersion.set(project.version.toString())
    destinationDirectory.set(file("$buildDir/confluent"))
}
