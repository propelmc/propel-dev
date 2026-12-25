package dev.propelmc.cli.testing

import dev.propelmc.cli.instant.BuildCandidate
import dev.propelmc.cli.instant.ChangeClassifier
import dev.propelmc.cli.instant.EscalationKind
import dev.propelmc.cli.instant.RedefineRequirement
import java.io.File
import java.net.URI
import javax.tools.JavaFileObject
import javax.tools.SimpleJavaFileObject
import javax.tools.ToolProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * For the tests of which changed methods are patched, and which need a fresh server as nothing
 * there would run them again. The plugins are compiled by javac, so that calls and lambdas are as
 * they are in real ones.
 */
internal abstract class RunOnceTestBase {

  @TempDir lateinit var output: File

  /** As much of Bukkit as these plugins need. The plugins' own classes are in `shop`. */
  private val bukkit =
      mapOf(
          "org.bukkit.plugin.java.JavaPlugin" to
              """
              public class JavaPlugin {
                public void onLoad() {}
                public void onEnable() {}
                public void onDisable() {}
                public org.bukkit.scheduler.BukkitScheduler scheduler() { return null; }
                public void setExecutor(org.bukkit.command.CommandExecutor executor) {}
              }
              """,
          "org.bukkit.command.CommandExecutor" to
              "public interface CommandExecutor { boolean onCommand(String[] args); }",
          "org.bukkit.event.Listener" to "public interface Listener {}",
          "org.bukkit.event.EventHandler" to "public @interface EventHandler {}",
          "org.bukkit.scheduler.BukkitScheduler" to
              """
              public interface BukkitScheduler {
                void runTask(Object plugin, Runnable task);
                void runTaskLater(Object plugin, Runnable task, long delay);
                void runTaskAsynchronously(Object plugin, Runnable task);
                void runTaskLaterAsynchronously(Object plugin, Runnable task, long delay);
                int scheduleSyncDelayedTask(Object plugin, Runnable task);
                int scheduleAsyncDelayedTask(Object plugin, Runnable task);
                void runTaskTimer(Object plugin, Runnable task, long delay, long period);
              }
              """,
          "org.bukkit.scheduler.BukkitRunnable" to
              """
              public abstract class BukkitRunnable implements Runnable {
                public void runTaskLater(Object plugin, long delay) {}
                public void runTaskTimer(Object plugin, long delay, long period) {}
              }
              """,
          "io.papermc.paper.plugin.bootstrap.PluginBootstrap" to
              "public interface PluginBootstrap { void bootstrap(Object context); }",
          "io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager" to
              """
              public interface LifecycleEventManager {
                interface Handler { void run(Object event); }
                interface Type { Handler newHandler(Handler handler); }
                void registerEventHandler(Object type, Handler handler);
              }
              """,
          "io.papermc.paper.plugin.loader.PluginLoader" to
              "public interface PluginLoader { void classloader(Object builder); }",
          "io.papermc.paper.threadedregions.scheduler.RegionScheduler" to
              """
              public interface RegionScheduler {
                void execute(Object plugin, Runnable task);
                void run(Object plugin, Consumer<Object> task);
                void runNow(Object plugin, Consumer<Object> task);
                void runDelayed(Object plugin, Consumer<Object> task, long delay);
              }
              """,
          "kotlin.coroutines.Continuation" to
              "public interface Continuation { void resumeWith(Object result); }",
          "lib.SuspendingPlugin" to
              """
              public class SuspendingPlugin extends org.bukkit.plugin.java.JavaPlugin {
                public Object onEnableAsync(kotlin.coroutines.Continuation next) { return null; }
              }
              """,
          "lib.EasyPlugin" to
              """
              public abstract class EasyPlugin extends org.bukkit.plugin.java.JavaPlugin {
                public final void onEnable() { start(); }
                protected abstract void start();
              }
              """,
      )

  private class Source(fqcn: String, private val text: String) :
      SimpleJavaFileObject(
          URI.create("string:///${fqcn.replace('.', '/')}.java"),
          JavaFileObject.Kind.SOURCE,
      ) {
    override fun getCharContent(ignoreEncodingErrors: Boolean) = text
  }

  protected fun compile(name: String, classes: List<String>): BuildCandidate {
    val shop = classes.associateBy { code ->
      val type = checkNotNull(Regex("""(?:class|interface|enum|record) (\w+)""").find(code))
      "shop.${type.groupValues[1]}"
    }
    val sources =
        (bukkit + shop).map { (fqcn, code) ->
          Source(fqcn, "package ${fqcn.substringBeforeLast('.')};\n$IMPORTS\n${code.trimIndent()}")
        }
    val directory = File(output, name)
    directory.deleteRecursively()
    directory.mkdirs()
    val options = listOf("-d", directory.path, "-proc:none", "--release", "21", "-Xlint:none")
    val javac = ToolProvider.getSystemJavaCompiler()
    assertTrue(javac.getTask(null, null, null, options, null, sources).call(), "it compiles")
    directory.listFiles { it.name != "shop" }.orEmpty().forEach { it.deleteRecursively() }
    return BuildCandidate.capture(listOf(directory), null)
  }

  /**
   * Why a plugin of these [classes] takes a fresh server when `BEFORE` in it becomes `AFTER`, or
   * null if it is patched. The first class is the main one.
   */
  protected fun reasonFor(vararg classes: String): String? {
    val old = compile("old", classes.toList())
    val new = compile("new", classes.map { it.replace("BEFORE", "AFTER") })
    val result =
        ChangeClassifier()
            .classify(BuildCandidate(old.classes, emptyMap()), sameTree(new), "shop.Shop")
    if (result.requirement == RedefineRequirement.BODY_ONLY) return null
    assertEquals(EscalationKind.LIFECYCLE_BODY, result.escalations.first().kind, "$result")
    return result.escalations.first().description
  }

  private fun sameTree(build: BuildCandidate) = BuildCandidate(build.classes, emptyMap())

  protected companion object {
    const val F = "static int f(String text) { return text.length(); }"
    private const val IMPORTS =
        "import java.util.*; import java.util.function.*; import org.bukkit.command.*; " +
            "import org.bukkit.event.*; import org.bukkit.plugin.java.*; " +
            "import org.bukkit.scheduler.*; import kotlin.coroutines.*; " +
            "import io.papermc.paper.plugin.lifecycle.event.*; " +
            "import io.papermc.paper.plugin.bootstrap.*; import io.papermc.paper.plugin.loader.*; " +
            "import io.papermc.paper.threadedregions.scheduler.*; import java.util.concurrent.*;"
  }
}
