package dev.propelmc.cli.commands

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.validate
import dev.propelmc.cli.Versions
import dev.propelmc.cli.ui.Ansi
import dev.propelmc.cli.ui.EXIT_CANCELLED
import dev.propelmc.cli.ui.InteractivePrompts
import dev.propelmc.cli.ui.PromptCancelledException
import dev.propelmc.cli.ui.TerminalUI
import java.io.File
import java.io.IOException

/** `propel create`: asks for everything, or with a name on the command line for nothing. */
internal class CreateCommand(
    private val ui: TerminalUI,
    private val prompts: InteractivePrompts,
    private val scaffolder: ProjectScaffolder = ProjectScaffolder(),
) : CliktCommand(name = "create") {
  private val directory by
      argument("directory", help = "Where to create the project; asks when left out").optional()
  private val displayName by option("--name", "-n", help = "The plugin's display name")
  private val paper by
      option("--paper", help = "Minecraft version (default: ${Versions.PAPER_DEFAULT})").validate {
        require(PAPER_VERSION.matches(it)) { "\"$it\" is not a Minecraft version, like 1.21.11" }
      }
  private val author by option("--author", "-a", help = "The plugin's author")
  private val kotlin by option("--kotlin", "-k", help = "Use Kotlin instead of Java").flag()
  private val eula by option("--eula", help = "Accept the Minecraft EULA ($EULA_URL)").flag()

  private val workingDir = File(System.getProperty("user.dir"))

  override fun help(context: Context) = "Create a new plugin project"

  override fun run() {
    try {
      ui.header(Versions.propelDev())
      create(directory?.let(::fromOptions) ?: ask())
    } catch (_: PromptCancelledException) {
      ui.cancelled()
      throw ProgramResult(EXIT_CANCELLED)
    } finally {
      prompts.endInteractiveView()
      ui.endView()
    }
  }

  private fun fromOptions(path: String): ProjectSpec {
    val dir = workingDir.resolve(path).normalize()
    val slug = slug(dir.name)
    val problem = nameProblem(slug, dir)
    if (problem != null) fail(problem)
    val author = author ?: defaultAuthor()
    return ProjectSpec(
        dir = dir,
        name = slug,
        displayName = displayName ?: words(slug).joinToString(" "),
        className = className(slug),
        packageName = packageName(author, slug),
        author = author,
        paperVersion = paper ?: Versions.PAPER_DEFAULT,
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
        paperVersion = version,
        kotlin = useKotlin,
        eula = eula || prompts.askForEula(),
    )
  }

  private fun askPaperVersion(): String {
    val default = Versions.PAPER.indexOf(Versions.PAPER_DEFAULT)
    return Versions.PAPER[prompts.select("Paper version", Versions.PAPER, default = default)]
  }

  /** Asks until [problem] finds nothing wrong. */
  private fun askValid(label: String, default: String, problem: (String) -> String?): String {
    while (true) {
      val answer = prompts.prompt(label, default)
      val wrong = problem(answer) ?: return answer
      ui.block { error(wrong) }
      // Without a terminal the same default would come back for ever.
      if (!prompts.isInteractive) throw ProgramResult(1)
    }
  }

  private fun create(spec: ProjectSpec) {
    try {
      ui.spin("Creating ${spec.name}...") { scaffolder.scaffold(spec) }
    } catch (e: IOException) {
      fail("Could not create ${spec.dir}: ${e.message}")
    }
    ui.block { success("${spec.displayName} is ready") }
    ui.block {
      val path = spec.dir.relativeToOrSelf(workingDir).path
      info("cd", "$path  ${Ansi.dim("switch to your project")}")
      info("propel", "dev  ${Ansi.dim("start the dev server")}")
      if (!spec.eula) {
        blank()
        eulaReminder()
      }
    }
  }

  private fun fail(message: String): Nothing {
    ui.block { error(message) }
    throw ProgramResult(1)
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

  private fun className(slug: String): String = words(slug).joinToString("")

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
    val PAPER_VERSION = Regex("""\d+\.\d+(\.\d+)?(-(pre|rc)-?\d+)?""")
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
