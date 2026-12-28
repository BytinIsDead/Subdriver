import org.gradle.api.file.DuplicatesStrategy
import org.gradle.jvm.tasks.Jar

plugins {
    java
    application
}

group = "com.subdriver"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    // All runtime dependencies are permissively licensed (Apache-2.0 or MIT).
    implementation("io.javalin:javalin:7.3.0")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.23.1")
    implementation("org.xerial:sqlite-jdbc:3.55.0.0")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.slf4j:slf4j-api:2.0.20")
    implementation("org.jmdns:jmdns:3.6.5")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.20")

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "com.subdriver.Main"
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 21
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}

// Builds one executable JAR that contains the application, dependencies, and /admin assets.
tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Builds a self-contained executable JAR."
    archiveClassifier = "all"
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes("Main-Class" to application.mainClass.get())
    }
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "module-info.class")
}

tasks.build {
    dependsOn("fatJar")
}
