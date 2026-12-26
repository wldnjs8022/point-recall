plugins {
    kotlin("jvm") version "2.3.21"
    kotlin("plugin.spring") version "2.3.21"
    id("org.springframework.boot") version "4.1.4"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.pointrecall"
version = "0.1.0"

java {
    toolchain {
        // 낮추지 않는다. 21에서는 막 뜬 서버에 요청이 몰리면 가상 스레드들이 서로를 기다리다 영원히 굳었다(docs/design.md 5번).
        languageVersion = JavaLanguageVersion.of(25)
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("tools.jackson.module:jackson-module-kotlin")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.postgresql:postgresql")
    // 실험에서 견줄 상대로만 쓴다.
    testImplementation("org.springframework.batch:spring-batch-core")
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("lab")
    }
}

// 실험. ./gradlew lab --tests '*StopLab*' 처럼 하나씩 돌린다. 결과는 docs/results에 CSV로 남는다.
tasks.register<Test>("lab") {
    val jar = tasks.bootJar.flatMap { it.archiveFile }
    dependsOn(tasks.bootJar)
    doFirst { systemProperty("recall.jar", jar.get().asFile.path) }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("lab")
    }
    maxHeapSize = "2g"
    outputs.upToDateWhen { false }
    testLogging.showStandardStreams = true
}
