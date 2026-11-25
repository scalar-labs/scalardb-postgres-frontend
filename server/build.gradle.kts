plugins {
    id("scalardb-postgres-frontend.fat-jar-conventions")
}

description = "The standalone ScalarDB PostgreSQL frontend: the engine as a runnable fat jar."

dependencies {
    implementation(project(":engine"))
    implementation(libs.slf4j.api)
    runtimeOnly(libs.slf4j.simple)
}

// ScalarDB core's caches on Caffeine 3, which uses VarHandles where 2 uses sun.misc.Unsafe: the server
// runs on Java 17 or later, where 3 runs, and core calls only builder and map methods 3 still has.
// Here, not in the engine: in a Cluster node, the node's own build decides the version
configurations.configureEach {
    resolutionStrategy.force(libs.caffeine)
    // see libs.versions.toml: CVE fixes ahead of ScalarDB
    resolutionStrategy.force(
        libs.bcprov, libs.bcpkix, libs.bcutil, libs.micrometer.core, libs.mssql.jdbc,
    )
}

// java -jar build/libs/scalardb-postgres-frontend.jar <scalardb.properties> [port]; no version in the
// name, so that scripts and docs need no change on a version bump (the image tag carries it)
tasks.shadowJar {
    archiveBaseName = "scalardb-postgres-frontend"
    archiveVersion = ""
    manifest {
        attributes("Main-Class" to "com.scalar.db.frontend.postgres.server.Main")
    }
}

// The container image's build context, from which dockerBuild builds it (see server/src/docker).
// Plain jars rather than the fat jar, so that an image layer holds each library as Gradle resolved it.
val image: Configuration by configurations.creating {
    extendsFrom(configurations.runtimeClasspath.get())
}

val imageJar by tasks.registering(Jar::class) {
    from(sourceSets.main.get().output)
    archiveFileName = "scalardb-postgres-frontend-server.jar"
    destinationDirectory = layout.buildDirectory.dir("image-jar")
}

tasks.register<Sync>("dockerContext") {
    description = "Assembles the container image's build context in build/docker."
    from("src/docker")
    into(layout.buildDirectory.dir("docker"))
    into("lib") {
        from(imageJar)
        from(image)
    }
}

// The image, into the local Docker daemon, labelled with the version and the commit
tasks.register<Exec>("dockerBuild") {
    description = "Builds the container image scalardb-postgres-frontend:<version>."
    dependsOn("dockerContext")
    val revision = providers.exec { commandLine("git", "rev-parse", "HEAD") }.standardOutput.asText
    workingDir = layout.buildDirectory.dir("docker").get().asFile
    commandLine(
        "docker", "build",
        "--build-arg", "IMAGE_VERSION=${project.version}",
        "--build-arg", "IMAGE_REVISION=${revision.get().trim()}",
        "-t", "scalardb-postgres-frontend:${project.version}",
        ".",
    )
}
