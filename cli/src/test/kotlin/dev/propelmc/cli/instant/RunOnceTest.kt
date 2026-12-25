package dev.propelmc.cli.instant

import java.io.File
import java.net.URI
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.tools.JavaFileObject
import javax.tools.SimpleJavaFileObject
import javax.tools.ToolProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Which changed methods are patched, and which need a fresh server as nothing there would run them
 * again. The plugins are compiled by javac, so that calls and lambdas are as they are in real ones.
 */
internal class RunOnceTest {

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
                void registerEventHandler(Object type, Handler handler);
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

  private fun compile(name: String, classes: List<String>): BuildCandidate {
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
    val options = listOf("-d", directory.path, "-proc:none", "--release", "17", "-Xlint:none")
    val javac = ToolProvider.getSystemJavaCompiler()
    assertTrue(javac.getTask(null, null, null, options, null, sources).call(), "it compiles")
    directory.listFiles { it.name != "shop" }.orEmpty().forEach { it.deleteRecursively() }
    return BuildCandidate.capture(listOf(directory), null)
  }

  /**
   * Why a plugin of these [classes] takes a fresh server when `BEFORE` in it becomes `AFTER`, or
   * null if it is patched. The first class is the main one.
   */
  private fun reasonFor(vararg classes: String): String? {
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

  // ── onEnable and onLoad ─────────────────────────────────────────────

  @Test
  fun `onEnable of a class between the main class and the plugin's base class`() {
    val reason =
        reasonFor(
            "public class Shop extends Middle {}",
            """class Middle extends Base { public void onEnable() { say("BEFORE"); } }""",
            "class Base extends JavaPlugin { void say(String text) {} }",
        )
    assertEquals("onEnable changed on Middle — it already ran and won't rerun", reason)
  }

  @Test
  fun `what a library's base class starts is taken for it, as nobody can tell`() {
    val reason =
        reasonFor(
            """class Shop extends lib.EasyPlugin { protected void start() { f("BEFORE"); } $F }"""
        )
    assertEquals("start changed on Shop — it already ran and won't rerun", reason)
  }

  @Test
  fun `but not its end, nor what the plugin calls itself`() {
    fun reason(shop: String, middle: String = "") =
        reasonFor(
            "class Shop extends Middle { $shop }",
            "class Middle extends lib.EasyPlugin { protected void start() { $middle } $F }",
        )
    val before = """f("BEFORE");"""
    assertEquals("start changed on Middle — it already ran and won't rerun", reason("", before))
    assertNull(reason("public void onDisable() { $before }"))
    assertNull(reason("@EventHandler void onJoin(Object e) { load(); } void load() { $before }"))
  }

  @Test
  fun `a suspending onEnable, which goes on from a class of its own`() {
    val reason =
        reasonFor(
            """
            class Shop extends lib.SuspendingPlugin {
              public Object onEnableAsync(Continuation next) { f("BEFORE"); return null; }
              $F
            }
            """,
            """
            class Next implements Continuation {
              Shop shop;
              public void resumeWith(Object result) { shop.onEnableAsync(this); }
            }
            """,
        )
    assertEquals("onEnableAsync changed on Shop — it already ran and won't rerun", reason)
  }

  @Test
  fun `what Paper runs before the server is there`() {
    val reason =
        reasonFor(
            "class Shop extends JavaPlugin {}",
            """
            class Boot implements PluginBootstrap {
              public void bootstrap(Object context) { f("BEFORE"); }
              $F
            }
            """,
        )
    assertEquals("bootstrap changed on Boot — it already ran and won't rerun", reason)
  }

  // ── What only they call ─────────────────────────────────────────────

  @Test
  fun `a method that only onEnable calls`() {
    val reason =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              public void onEnable() { registerCommands(); }
              private void registerCommands() { f("BEFORE"); }
              $F
            }
            """
        )
    assertEquals(
        "registerCommands changed on Shop — it only runs from onEnable, which won't rerun",
        reason,
    )
  }

  @Test
  fun `over other classes, their constructors and their overrides`() {
    fun reason(shops: String, open: String = "") =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              Shops shops;
              public void onLoad() { shops = new Harbour(); shops.open(); }
            }
            """,
            "abstract class Shops { Shops() { $shops } abstract void open(); $F }",
            "class Harbour extends Shops { void open() { $open } }",
        )
    assertEquals(
        "the constructor changed on Shops — it only runs from onLoad, which won't rerun",
        reason(shops = """f("BEFORE");"""),
    )
    assertEquals(
        "open changed on Harbour — it only runs from onLoad, which won't rerun",
        reason(shops = "", open = """f("BEFORE");"""),
    )
  }

  @Test
  fun `a method that is inherited, and what super means`() {
    fun reason(shop: String, base: String = "") =
        reasonFor(
            "class Shop extends Base { public void onEnable() { load(); new Harbour(); } $shop }",
            """class Base extends JavaPlugin { void load() { $base } $F }""",
            "class Quay { }",
            """class Harbour extends Quay { Harbour() { Base.f("BEFORE"); } }""",
        )
    val harbour =
        "the constructor changed on Harbour — it only runs from onEnable, which won't rerun"
    assertEquals(harbour, reason("@EventHandler void onJoin(Object event) { new Quay(); }"))
    val before = """f("BEFORE");"""
    assertEquals(
        "load changed on Base — it only runs from onEnable, which won't rerun",
        reason("", before),
    )
    assertNull(reason("@EventHandler void onJoin(Object event) { new Harbour(); load(); }", before))
    assertEquals(
        "load changed on Shop — it only runs from onEnable, which won't rerun",
        reasonFor(
            """
            class Shop extends Base {
              public void onEnable() { load(); }
              void load() { f("BEFORE"); }
              @EventHandler void onJoin(Object event) { super.load(); }
            }
            """,
            "class Base extends JavaPlugin { void load() { } $F }",
        ),
    )
  }

  @Test
  fun `what a static initializer or the plugin's constructor calls`() {
    assertEquals(
        "load changed on Prices — it only runs from a static initializer, which won't rerun",
        reasonFor(
            "class Shop extends JavaPlugin {}",
            """class Prices { static int ALL = load(); static int load() { return f("BEFORE"); } $F }""",
        ),
    )
    assertEquals(
        "the constructor changed on Prices — it only runs from a static initializer, which " +
            "won't rerun",
        reasonFor(
            "class Shop extends JavaPlugin {}",
            """class Prices { static final Prices ALL = new Prices(); Prices() { f("BEFORE"); } $F }""",
        ),
    )
    assertEquals(
        "load changed on Shop — it only runs from the plugin's constructor, which won't rerun",
        reasonFor(
            """class Shop extends JavaPlugin { int a = load(); int load() { return f("BEFORE"); } $F }"""
        ),
    )
  }

  @Test
  fun `a lambda that runs at once or a single time`() {
    fun reason(call: String) =
        reasonFor(
            "class Shop extends JavaPlugin { List<String> names; public void onEnable() { $call } $F }"
        )
    val lambda =
        "a lambda of onEnable changed on Shop — it only runs from onEnable, which won't rerun"
    assertEquals(lambda, reason("""names.forEach(name -> f("BEFORE"));"""))
    assertEquals(lambda, reason("""names.stream().map(name -> f("BEFORE")).toList();"""))
    assertEquals(lambda, reason("""scheduler().runTask(this, () -> f("BEFORE"));"""))
    assertEquals(lambda, reason("""new Thread(() -> f("BEFORE")).start();"""))
    // Paper's way to add commands. It runs again with `/minecraft:reload` alone.
    val events = "LifecycleEventManager events = null; events.registerEventHandler"
    assertEquals(lambda, reason("""$events("commands", event -> f("BEFORE"));"""))
  }

  @Test
  fun `a task or a thread that is a class of its own`() {
    fun reason(base: String, start: String) =
        reasonFor(
            "class Shop extends JavaPlugin { public void onEnable() { new Import().$start; } }",
            """class Import extends $base { public void run() { f("BEFORE"); } $F }""",
        )
    val run = "run changed on Import — it only runs from onEnable, which won't rerun"
    assertEquals(run, reason("BukkitRunnable", "runTaskLater(this, 20)"))
    assertEquals(run, reason("Thread", "start()"))
    assertNull(reason("BukkitRunnable", "runTaskTimer(this, 0, 20)"))
  }

  @Test
  fun `what a thread calls in a loop goes on being called`() {
    fun reason(fetch: String, run: String, start: String = "new Thread(this::run).start();") =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              boolean isOpen;
              public void onEnable() { $start }
              void run() { $run }
              void fetch() { $fetch }
              $F
            }
            """
        )
    val before = """f("BEFORE");"""
    assertNull(reason(before, "while (isOpen) { fetch(); }"))
    assertNull(reason(before, "do { fetch(); } while (isOpen);"))
    assertNull(reason(before, "while (isOpen) { List.of(1).forEach(one -> fetch()); }"))
    assertEquals(
        "run changed on Shop — it only runs from onEnable, which won't rerun",
        reason("", "while (isOpen) { fetch(); $before }"),
    )
    val fetch = "fetch changed on Shop — it only runs from onEnable, which won't rerun"
    assertEquals(fetch, reason(before, "fetch(); while (isOpen) { } "))
    assertEquals(fetch, reason(before, "while (isOpen) { fetch(); }", "run();"))
    val task = "scheduler().runTask(this, this::run);"
    assertEquals(fetch, reason(before, "while (isOpen) { fetch(); }", task))
    assertNull(
        reasonFor(
            "class Shop extends JavaPlugin { public void onEnable() { new Import().start(); } }",
            """
            class Import extends Thread {
              public void run() { while (isAlive()) fetch(); }
              void fetch() { $before }
              $F
            }
            """,
        )
    )
  }

  @Test
  fun `a lambda that the plugin's own code runs at once`() {
    val reason =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              List<String> names;
              public void onEnable() { each(name -> f("BEFORE")); }
              private void each(Consumer<String> what) { for (String name : names) what.accept(name); }
              $F
            }
            """
        )
    assertEquals(
        "a lambda of onEnable changed on Shop — it only runs from onEnable, which won't rerun",
        reason,
    )
  }

  @Test
  fun `a lambda that the plugin's own code gives to who runs it once`() {
    fun reason(shop: String = "", tasks: String = "") =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              public void onEnable() { Tasks.sync(this, () -> f("BEFORE")); $shop }
              $F
            }
            """,
            """
            class Tasks {
              static void sync(Shop shop, Runnable task) { shop.scheduler().runTask(shop, task); }
              $tasks
            }
            """,
        )
    val lambda =
        "a lambda of onEnable changed on Shop — it only runs from onEnable, which won't rerun"
    assertEquals(lambda, reason())
    assertEquals(lambda, reason("scheduler().runTaskTimer(this, () -> { }, 0, 20);"))
    // Nobody can tell which lambdas come to it.
    for (every in listOf("task", "() -> task.run()")) {
      val body = "shop.scheduler().runTaskTimer(shop, $every, 0, 20);"
      assertNull(reason(tasks = "static void every(Shop shop, Runnable task) { $body }"), every)
    }
  }

  @Test
  fun `a lambda is called so in Kotlin, too`() {
    val lambda = "onEnable\$lambda\$0"
    val reason =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              public void onEnable() { $lambda(); }
              static void $lambda() { f("BEFORE"); }
              $F
            }
            """
        )
    assertEquals(
        "a lambda of onEnable changed on Shop — it only runs from onEnable, which won't rerun",
        reason,
    )
  }

  // ── What something else can call ────────────────────────────────────

  @Test
  fun `an event, a command and the end of the plugin run it again`() {
    fun reason(caller: String) =
        reasonFor(
            """
            class Shop extends JavaPlugin implements Listener, CommandExecutor {
              public void onEnable() { load(); }
              void load() { f("BEFORE"); }
              public boolean onCommand(String[] args) { return true; }
              $caller
              $F
            }
            """
        )
    assertEquals("load changed on Shop — it only runs from onEnable, which won't rerun", reason(""))
    assertNull(reason("@EventHandler void onJoin(Object event) { load(); }"))
    assertNull(reason("public void onDisable() { load(); }"))
    assertNull(reason("public boolean onCommand(String args) { load(); return true; }"))
    val again = "load(); if (more) onCommand(args, false); return true;"
    assertNull(reason("public boolean onCommand(String[] args, boolean more) { $again }"))
  }

  @Test
  fun `a class that has nothing of the server's`() {
    fun reason(caller: String) =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              public void onEnable() { load(); }
              static void load() { f("BEFORE"); }
              $F
            }
            """,
            "class Commands { $caller }",
        )
    val load = "load changed on Shop — it only runs from onEnable, which won't rerun"
    assertEquals(load, reason("void sell() { Shop.load(); }"))
    assertNull(reason("@EventHandler void sell() { Shop.load(); }"))
    assertNull(reason("public String toString() { Shop.load(); return null; }"))
  }

  @Test
  fun `the code that counts is the new one`() {
    // To javac, the condition is a constant: only the new code has the call.
    val handler = """@EventHandler void onJoin(Object e) { if ("BEFORE" == "AFTER") load(); }"""
    assertNull(
        reasonFor(
            """
            class Shop extends JavaPlugin {
              public void onEnable() { load(); }
              void load() { f("BEFORE"); }
              $handler
              $F
            }
            """
        )
    )
  }

  @Test
  fun `a lambda that is kept for later`() {
    fun reason(call: String, more: String = "") =
        reasonFor(
            """
            class Shop extends JavaPlugin implements Listener {
              Map<String, Runnable> commands;
              public void onEnable() { $call }
              void load() { f("BEFORE"); }
              $more
              $F
            }
            """
        )
    assertNull(reason("setExecutor(args -> { load(); return true; });"))
    assertNull(reason("scheduler().runTaskTimer(this, this::load, 0, 20);"))
    assertNull(reason("Runnable task = () -> load(); scheduler().runTaskTimer(this, task, 0, 20);"))
    val run = "@EventHandler void on(Object event) { commands.get(event).run(); }"
    assertNull(reason("""commands.put("load", this::load);""", run))
    assertNull(reason("add(this::load);", "void add(Runnable command) {} $run"))
    val timer = "void every(Runnable task) { scheduler().runTaskTimer(this, task, 0, 20); }"
    assertNull(reason("every(this::load);", timer))
    assertNull(reason("load(); every(this::load);", timer))
  }

  @Test
  fun `an interface of the plugin's own counts for its lambdas as for its classes`() {
    fun reason(caller: String) =
        reasonFor(
            """
            class Shop extends JavaPlugin implements Listener {
              Part[] parts = { new Boats(), () -> load() };
              void load() { f("BEFORE"); }
              void startAll() { for (Part part : parts) part.start(); }
              public void onEnable() { startAll(); }
              $caller
              $F
            }
            """,
            "interface Part { void start(); }",
            """class Boats implements Part { public void start() { } }""",
        )
    assertEquals("load changed on Shop — it only runs from onEnable, which won't rerun", reason(""))
    assertNull(reason("@EventHandler void onJoin(Object event) { startAll(); }"))
  }

  @Test
  fun `what nobody is known to call is patched`() {
    assertNull(reasonFor("""class Shop extends JavaPlugin { void byName() { f("BEFORE"); } $F }"""))
    assertNull(
        reasonFor(
            "class Shop extends JavaPlugin {}",
            """class Api { public void sell() { f("BEFORE"); } $F }""",
        )
    )
  }

  @Test
  fun `a reload command that calls onEnable does not make it run again`() {
    val reason =
        reasonFor(
            """
            class Shop extends JavaPlugin implements CommandExecutor {
              public void onEnable() { load(); }
              void load() { f("BEFORE"); }
              public boolean onCommand(String[] args) { onDisable(); onEnable(); return true; }
              $F
            }
            """
        )
    assertEquals("load changed on Shop — it only runs from onEnable, which won't rerun", reason)
  }

  // ── Kotlin ──────────────────────────────────────────────────────────

  @Test
  fun `what Kotlin makes of objects, default arguments and lambdas`() {
    val name = "dev/propelmc/cli/instant/KotlinShop"
    val classes =
        listOf(name, "$name\$Prices", "$name\$Companion").map {
          val bytes = checkNotNull(javaClass.getResourceAsStream("/$it.class")).readBytes()
          checkNotNull(Fingerprints.parse(bytes))
        }
    val graph = CallGraph(classes, name)
    val onlyFrom =
        classes
            .flatMap { type -> type.methods.map { it.name to graph.onlyFrom(type.name, it) } }
            .toMap()
    val start = listOf("load", "load\$default", "read", "onEnable\$lambda$0", "register")
    assertEquals(start.associateWith { "onEnable" }, onlyFrom.filterKeys(start::contains))
    assertEquals("a static initializer", onlyFrom["first"])
    val later = listOf("onEnable\$lambda$2", "refresh", "price")
    assertEquals(later.associateWith { null }, onlyFrom.filterKeys(later::contains))
  }

  private companion object {
    const val F = "static int f(String text) { return text.length(); }"
    const val IMPORTS =
        "import java.util.*; import java.util.function.*; import org.bukkit.command.*; " +
            "import org.bukkit.event.*; import org.bukkit.plugin.java.*; " +
            "import org.bukkit.scheduler.*; import kotlin.coroutines.*; " +
            "import io.papermc.paper.plugin.lifecycle.event.*; " +
            "import io.papermc.paper.plugin.bootstrap.*;"
  }
}

/**
 * As much of a plugin in Kotlin as [RunOnceTest] needs, where the compiler has shapes of its own.
 */
@Suppress("unused")
internal class KotlinShop(private val scheduler: ScheduledExecutorService) {
  fun onEnable() {
    load()
    Prices.read()
    register(this)
    listOf(1).stream().map { it + 1 }.toList()
    scheduler.scheduleAtFixedRate({ refresh() }, 0, 1, TimeUnit.SECONDS)
  }

  private fun load(name: String = "prices.yml") = name.length

  private fun refresh() = Prices.price()

  object Prices {
    private val all = first()

    private fun first() = System.nanoTime()

    fun read() = all

    fun price() = all
  }

  companion object {
    fun register(shop: KotlinShop) = shop.hashCode()
  }
}
