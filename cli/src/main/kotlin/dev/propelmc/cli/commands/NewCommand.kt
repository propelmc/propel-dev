package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.propelmc.cli.Versions
import dev.propelmc.cli.config.ServerSource
import dev.propelmc.cli.propel.PropelApiException
import dev.propelmc.cli.propel.PropelEnvironment
import dev.propelmc.cli.ui.Ansi
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.io.IOException

/** `propel dev new`: asks for everything, or with a name on the command line for nothing. */
internal class NewCommand(
    ui: TerminalUI,
    private val prompts: InteractivePrompts,
    environment: PropelEnvironment,
    private val services: SetupServices,
    private val scaffolder: ProjectScaffolder = ProjectScaffolder(),
) : PropelCommand("new", ui, environment) {
  private val directory by
      argument("DIRECTORY", help = "Where to create the project; asks when left out").optional()
  private val displayName by option("--name", help = "The plugin's display name")
  private val paper by paperOption("Minecraft version (default: ${Versions.PAPER_DEFAULT})")
  private val author by option("--author", help = "The plugin's author")
  private val kotlin by option("--kotlin", help = "Use Kotlin instead of Java").flag()
  private val eula by eulaOption()
  private val warm by warmOption()
  private val noCi by option("--no-ci", help = "Leave out the GitHub workflow and AGENTS.md").flag()

  private val workingDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) = "Create a new plugin project"

  override fun act() {
    try {
      if (directory == null && !prompts.isInteractive) {
        throw CommandFailed(
            PropelApiException.INVALID_ARGUMENT,
            "The project has no name, and nobody is here to ask",
            listOf("Give it a directory: 'propel dev new my-plugin'"),
        )
      }
      ui.header(Versions.propelDev())
      val spec = directory?.let(::fromOptions) ?: ask()
      // Everything is answered, and what follows can take long: Ctrl-C has to end it.
      prompts.endInteractiveView()
      create(spec.copy(paper = services.forRecipe(ui, spec.paper), ci = !noCi))
    } finally {
      prompts.endInteractiveView()
    }
  }

  private fun fromOptions(path: String): ProjectSpec {
    val dir = workingDir.resolve(path).normalize()
    val slug = slug(dir.name)
    nameProblem(slug, dir)?.let { throw CommandFailed(PropelApiException.INVALID_ARGUMENT, it) }
    val author = author ?: defaultAuthor()
    return ProjectSpec(
        dir = dir,
        name = slug,
        displayName = displayName ?: words(slug).joinToString(" "),
        className = className(slug),
        packageName = packageName(author, slug),
        author = author,
        paper = paper ?: ServerSource.Managed(Versions.PAPER_DEFAULT),
        kotlin = kotlin,
        eula = eula,
    )
  }

  private fun ask(): ProjectSpec {
    prompts.beginInteractiveView()
    ui.subtitle("Let's make a new Paper plugin")
    val displayName =
        askValid("Plugin name", displayName ?: "My Plugin") {
          val slug = slug(it)
          nameProblem(slug, workingDir.resolve(slug))
        }
    val slug = slug(displayName)
    val author = prompts.prompt("Author", author ?: defaultAuthor())
    val packageName =
        askValid("Package", packageName(author, slug)) {
          "Not a package name: use lowercase segments, like com.example.myplugin"
              .takeUnless { _ -> PACKAGE.matches(it) && it.split('.').none(KEYWORDS::contains) }
        }
    val version = paper ?: askPaperVersion()
    val useKotlin = kotlin || prompts.select("Language", listOf("Java", "Kotlin")) == 1
    return ProjectSpec(
        dir = workingDir.resolve(slug),
        name = slug,
        displayName = displayName,
        className = className(slug),
        packageName = packageName,
        author = author,
        paper = version,
        kotlin = useKotlin,
        eula = eula || prompts.askForEula(),
    )
  }

  private fun askPaperVersion() =
      ServerSource.Managed(Versions.PAPER[prompts.select("Paper version", Versions.PAPER)])

  /** Asks until [problem] finds nothing wrong. */
  private fun askValid(label: String, default: String, problem: (String) -> String?): String {
    while (true) {
      val answer = prompts.prompt(label, default)
      val wrong = problem(answer) ?: return answer
      ui.block { error(wrong) }
    }
  }

  private fun create(spec: ProjectSpec) {
    try {
      ui.spin("Creating ${spec.name}...") { scaffolder.scaffold(spec) }
    } catch (e: IOException) {
      throw CommandFailed(INTERNAL, "Could not create ${spec.dir}: ${e.message}").because(e)
    }
    ui.block {
      success("${spec.displayName} is ready")
      if (spec.paper.version !in Versions.PAPER) {
        val tried = Versions.PAPER.joinToString(" and ")
        warning("New projects were only tried with Paper $tried, so the build may need a change")
      }
      if (spec.ci && spec.repository != null) {
        status("It has no GitHub workflow, as those only run from the top of a repository")
      }
    }
    if (warm) services.warmUp.afterSetup(spec.dir, spec.eula)
    if (ui.quiet && spec.eula) return
    ui.block {
      if (!ui.quiet) {
        val path = spec.dir.relativeToOrSelf(workingDir).path
        info("cd", "$path  ${Ansi.dim("switch to your project")}")
        info("propel", "dev  ${Ansi.dim("start the dev server")}")
        info("propel", "box start  ${Ansi.dim("a clean server, with what ./gradlew build made")}")
      }
      if (!spec.eula) {
        if (!ui.quiet) blank()
        status(EULA_REMINDER)
      }
    }
  }

  // ── Names ───────────────────────────────────────────────────────────

  private fun nameProblem(slug: String, dir: File): String? =
      when {
        // It becomes a class name, which cannot start with a digit.
        slug.firstOrNull()?.isLetter() != true -> "A project name needs to start with a letter"
        dir.exists() -> "${dir.relativeToOrSelf(workingDir).path} already exists"
        else -> null
      }

  private fun slug(name: String): String =
      name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

  private fun words(slug: String): List<String> =
      slug.split('-').map { it.replaceFirstChar(Char::uppercase) }

  private fun className(slug: String): String =
      words(slug).joinToString("").let { if (it in IMPORTED) "${it}Main" else it }

  private fun packageName(author: String, slug: String): String {
    val owner = author.lowercase().replace(Regex("[^a-z0-9]"), "").trimStart { it.isDigit() }
    return "me.${owner.ifEmpty { "author" }}.${slug.replace("-", "")}".split('.').joinToString(
        "."
    ) {
      if (it in KEYWORDS) "${it}_" else it
    }
  }

  private fun defaultAuthor(): String = System.getProperty("user.name") ?: "author"

  private companion object {
    /** What the first classes use, none of which can then be called the same. */
    val IMPORTED =
        setOf("JavaPlugin", "Command", "CommandSender", "MockBukkit", "Test") +
            setOf("BeforeEach", "AfterEach", "Override", "String", "Array", "Boolean")

    val PACKAGE = Regex("""[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)*""")

    /** Lowercase words Java or Kotlin reserve, which a package segment must not be. */
    val KEYWORDS: Set<String> =
        ("abstract as assert boolean break byte case catch char class const continue default do " +
                "double else enum extends false final finally float for fun goto if implements " +
                "import in instanceof int interface is long native new null object package " +
                "private protected public return short static strictfp super switch synchronized " +
                "this throw throws transient true try typealias typeof val var void volatile " +
                "when while")
            .split(' ')
            .toSet()
  }
}
