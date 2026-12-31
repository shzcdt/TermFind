plugins {
    id("java")
    id("application")
    id("org.springframework.boot") version "4.1.0"
    id("io.spring.dependency-management") version "1.1.7"
}

application {
    mainClass.set("org.idubinov.termfind.SpringBootAppApplication")
}

group = "org.idubinov.example"
version = "1.0-SNAPSHOT"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

repositories {
    mavenCentral()
}

extra["junit-jupiter.version"] = "5.13.4"

dependencies {
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("com.github.rholder:snowball-stemmer:1.3.0.581.1")
    implementation("org.apache.poi:poi-ooxml:5.3.0")
    implementation("org.scilab.forge:jlatexmath:1.0.7")

    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")

    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.0.3")
    runtimeOnly("org.postgresql:postgresql:42.7.13")

    implementation("org.telegram:telegrambots:6.9.0")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.apache.lucene:lucene-core:9.12.3")
}

tasks.test {
    useJUnitPlatform { excludeTags("benchmark") }
}

tasks.register<Test>("benchmark") {
    description = "Compare full scan, PostgreSQL GIN and Lucene on disposable test containers"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("benchmark") }
    testLogging.showStandardStreams = true
    outputs.upToDateWhen { false }
}
