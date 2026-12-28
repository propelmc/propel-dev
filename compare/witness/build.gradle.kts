plugins { java }

group = "dev.propelmc.witness"

version = "1"

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

repositories {
  mavenCentral()
  maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies { compileOnly("io.papermc.paper:paper-api:26.1.2.build.+") }

tasks.jar { manifest { attributes("paperweight-mappings-namespace" to "mojang") } }
