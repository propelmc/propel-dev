package dev.propelmc.cli.instant

import dev.propelmc.cli.testing.RunOnceTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** What only runs as the plugin starts, so that a patch of it changes nothing. */
internal class RunOnceTest : RunOnceTestBase() {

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
    for (end in listOf("onDisable", "onPluginStop", "beforeShutdown", "unload", "onReload")) {
      assertNull(reason("public void $end() { $before }"), end)
    }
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
    fun reason(type: String, method: String) =
        reasonFor(
            "class Shop extends JavaPlugin {}",
            """
            class Boot implements $type {
              public void $method(Object context) { f("BEFORE"); }
              $F
            }
            """,
        )
    for ((type, method) in
        listOf("PluginBootstrap" to "bootstrap", "PluginLoader" to "classloader")) {
      assertEquals(
          "$method changed on Boot — it already ran and won't rerun",
          reason(type, method),
      )
    }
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
        "the constructor or a field's first value changed on Shops — it only runs from onLoad, " +
            "which won't rerun",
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
        "the constructor or a field's first value changed on Harbour — it only runs from onEnable, " +
            "which won't rerun"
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
        "the constructor or a field's first value changed on Prices — it only runs from a static " +
            "initializer, which won't rerun",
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
  fun `a class of its own that somebody runs once`() {
    fun reason(start: String) =
        reasonFor(
            "class Shop extends JavaPlugin { public void onEnable() { $start } }",
            """class Import extends BukkitRunnable { public void run() { f("BEFORE"); } $F }""",
        )
    val run = "run changed on Import — it only runs from onEnable, which won't rerun"
    assertEquals(run, reason("scheduler().runTask(this, new Import());"))
    assertEquals(run, reason("new Thread(new Import()).start();"))
    assertEquals(
        run,
        reason("Runnable task = new Import(); Executors.newCachedThreadPool().submit(task);"),
    )
    assertEquals(run, reason("BukkitRunnable task = new Import(); task.runTaskLater(this, 20);"))
    assertNull(reason("BukkitRunnable task = new Import(); task.runTaskTimer(this, 0, 20);"))
    assertNull(reason("scheduler().runTaskTimer(this, new Import(), 0, 20);"))
    // Somebody else's timer has nothing to do with it, not even after a cast.
    val timer = "Runnable other = null; scheduler().runTaskTimer(this, other, 0, 20);"
    assertEquals(run, reason("scheduler().runTask(this, (Runnable) (Object) new Import()); $timer"))
  }

  @Test
  fun `everything that is known to run a lambda once`() {
    val calls =
        listOf(
            "List.of(1).stream().forEach(one -> f(null));",
            "Optional.of(1).ifPresent(one -> f(null));",
            "list.forEach(one -> f(null));",
            "list.removeIf(one -> f(null) > 0);",
            "list.replaceAll(one -> f(null));",
            "list.sort((one, other) -> f(null));",
            "map.compute(1, (key, old) -> f(null));",
            "map.computeIfAbsent(1, key -> f(null));",
            "map.computeIfPresent(1, (key, old) -> f(null));",
            "map.merge(1, 2, (old, more) -> f(null));",
            "events.registerEventHandler(null, event -> f(null));",
            "events.registerEventHandler(null, type.newHandler(event -> f(null)));",
            "scheduler().runTask(this, () -> f(null));",
            "scheduler().runTaskLater(this, () -> f(null), 20);",
            "scheduler().scheduleSyncDelayedTask(this, () -> f(null));",
            "scheduler().runTaskAsynchronously(this, () -> f(null));",
            "scheduler().runTaskLaterAsynchronously(this, () -> f(null), 20);",
            "scheduler().scheduleAsyncDelayedTask(this, () -> f(null));",
            "new Thread(() -> f(null)).start();",
            "Thread.startVirtualThread(() -> f(null));",
            "Thread.ofVirtual().start(() -> f(null));",
            "Thread.ofPlatform().unstarted(() -> f(null)).start();",
            "CompletableFuture.runAsync(() -> f(null));",
            "threads.execute(() -> f(null));",
            "threads.submit(() -> f(null));",
            "threads.schedule(() -> f(null), 1, TimeUnit.SECONDS);",
            "region.execute(this, () -> f(null));",
            "region.run(this, task -> f(null));",
            "region.runNow(this, task -> f(null));",
            "region.runDelayed(this, task -> f(null), 20);",
        )
    val later =
        listOf(
            "scheduler().runTaskTimer(this, () -> f(null), 0, 20);",
            "threads.scheduleAtFixedRate(() -> f(null), 1, 1, TimeUnit.SECONDS);",
        )
    val fields =
        "List<Integer> list; Map<Integer, Integer> map; ScheduledExecutorService threads; " +
            "RegionScheduler region; LifecycleEventManager events; LifecycleEventManager.Type type;"
    val methods = (calls + later).mapIndexed { at, call -> "void m$at() { $call }" }
    val all = methods.indices.joinToString(" ") { "m$it();" }
    val shop =
        "class Shop extends JavaPlugin { $fields void onEnable() { $all } ${methods.joinToString(" ")} static int f(String text) { return 1; } }"
    val classes =
        compile("all", listOf(shop.replace("void onEnable", "public void onEnable")))
            .classes
            .values
            .map { checkNotNull(Fingerprints.parse(it)) }
    val graph = CallGraph(classes, "shop/Shop")
    val lambdas = classes.single().methods.filter { it.name.startsWith("lambda$") }
    val again =
        lambdas
            .filter { graph.onlyFrom("shop/Shop", it) == null }
            .map { (calls + later)[it.name.split("$")[1].drop(1).toInt()] }
    assertEquals((calls + later).size, lambdas.size)
    assertEquals(later.toSet(), again.toSet())
  }

  @Test
  fun `what the user calls a lambda that is not in a method`() {
    val where = "changed on Shop — it only runs from"
    fun reason(place: String) = reasonFor("class Shop extends JavaPlugin { $place $F }")
    val call = """List.of(1).forEach(one -> f("BEFORE"));"""
    assertEquals(
        "a lambda of the constructor $where the plugin's constructor, which won't rerun",
        reason("Shop() { $call }"),
    )
    assertEquals(
        "a lambda of a static initializer $where a static initializer, which won't rerun",
        reason("static { $call }"),
    )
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
    // Such loops end by themselves, so a thread that began at the start is through with them.
    assertEquals(fetch, reason(before, "for (int i = 0; i < 9; i++) fetch();"))
    assertEquals(fetch, reason(before, "for (int one : List.of(1)) fetch();"))
    assertEquals(fetch, reason(before, "for (int one : new int[9]) fetch();"))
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
    for (every in listOf("task", "() -> task.run()", "task::run")) {
      val body = "shop.scheduler().runTaskTimer(shop, $every, 0, 20);"
      assertNull(reason(tasks = "static void every(Shop shop, Runnable task) { $body }"), every)
    }
  }

  @Test
  fun `what the user calls what kotlinc has names of its own for`() {
    fun reason(name: String) =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              public void onEnable() { $name(); }
              static void $name() { f("BEFORE"); }
              $F
            }
            """
        )
    for ((name, words) in
        listOf(
            "onEnable\$lambda\$0" to "a lambda of onEnable",
            "_init_\$lambda\$0" to "a lambda of the constructor",
            "prices_delegate\$lambda\$0" to "a lambda of prices",
            "load\$default" to "load",
        )) {
      assertEquals(
          "$words changed on Shop — it only runs from onEnable, which won't rerun",
          reason(name),
      )
    }
  }
}
