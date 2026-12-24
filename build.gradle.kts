plugins {
    java
    id("java-library")
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

group = "com.bladeaxe"
version = "7.0.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.+")
    compileOnly("net.kyori:adventure-nbt:5.2.0")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

// Reads the line MC_SECRET=... of the .env file. Git ignores that file.
val mcSecret = providers.fileContents(layout.projectDirectory.file(".env")).asText.map { text ->
    text.lines()
        .map { it.trim('\uFEFF', ' ', '\t') }
        .firstOrNull { it.startsWith("MC_SECRET=") }
        ?.substringAfter("=")
        ?.trim()
        ?.removeSurrounding("\"")
        .orEmpty()
}.orElse("")

tasks {
    runServer {
        // Configure the Minecraft version for our task.
        // This is the only required configuration besides applying the plugin.
        // Your plugin's jar (or shadowJar if present) will be used automatically.
        minecraftVersion("26.3")
        jvmArgs("-Xms2G", "-Xmx2G")
    }

    processResources {
        val props = mapOf("version" to version, "description" to project.description)
        filesMatching("paper-plugin.yml") {
            expand(props)
        }

        // The build puts the secret from the .env file into config.yml.
        val secret = mcSecret.get()
        if (secret.isEmpty()) {
            logger.warn("MC_SECRET is not in the .env file. The plugin will have no secret.")
        }
        // A change of the secret must build config.yml again.
        inputs.property("mcSecret", secret)
        filesMatching("config.yml") {
            expand("MC_SECRET" to secret)
        }
    }
}
