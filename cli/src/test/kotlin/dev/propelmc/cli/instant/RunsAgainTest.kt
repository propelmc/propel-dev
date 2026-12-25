package dev.propelmc.cli.instant

import dev.propelmc.cli.testing.RunOnceTestBase
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode

/** What a running server can come to once more, so that a patch does. */
internal class RunsAgainTest : RunOnceTestBase() {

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
    assertNull(reason("public void sell(boolean more) { load(); if (more) sell(false); }"))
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
  fun `a lambda that goes elsewhere than to the next call`() {
    fun reason(call: String) =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              Map<String, Runnable> commands;
              public void onEnable() { load(); $call }
              void load() { f("BEFORE"); }
              void other() {}
              $F
            }
            """
        )
    val task = "scheduler().runTask(this, () -> other());"
    assertNull(reason("""commands.put("load", this::load); $task"""))
    assertNull(reason("Runnable load = this::load; $task commands.put(null, load);"))
    assertNull(
        reason(
            "scheduler().runTaskTimer(this, commands == null ? this::load : this::other, 0, 20);"
        )
    )
    assertNull(reason("Collections.addAll(commands.values(), this::other, this::load); $task"))
    assertEquals(
        "load changed on Shop — it only runs from onEnable, which won't rerun",
        reason(
            "java.util.stream.Stream.<Runnable>of(this::other, this::load).forEach(Runnable::run);"
        ),
    )
    // Here it is the task, though something else is handed over in between.
    assertEquals(
        "load changed on Shop — it only runs from onEnable, which won't rerun",
        reason(
            "Runnable load = this::load; commands.put(null, this::other); scheduler().runTask(this, load);"
        ),
    )
  }

  @Test
  fun `a task that starts itself again`() {
    fun reason(tick: String) =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              public void onEnable() { tick(); }
              void tick() { f("BEFORE"); $tick }
              $F
            }
            """
        )
    val tick = "tick changed on Shop — it only runs from onEnable, which won't rerun"
    assertNull(reason("scheduler().runTaskLater(this, this::tick, 20);"))
    assertNull(reason("scheduler().runTaskLater(this, () -> tick(), 20);"))
    assertEquals(tick, reason("if (scheduler() == null) tick();"))
    assertEquals(tick, reason("List.of(1).forEach(one -> tick());"))
    assertNull(
        reasonFor(
            "class Shop extends JavaPlugin { public void onEnable() { new Tick().runTaskLater(this, 20); } }",
            """
            class Tick extends BukkitRunnable {
              public void run() { f("BEFORE"); new Tick().runTaskLater(null, 20); }
              $F
            }
            """,
        )
    )
  }

  @Test
  fun `a task that the plugin also runs by hand`() {
    fun reason(start: String) =
        reasonFor(
            "class Shop extends JavaPlugin { public void onEnable() { $start } }",
            """class Save extends BukkitRunnable { public void run() { f("BEFORE"); } $F }""",
        )
    val run = "run changed on Save — it only runs from onEnable, which won't rerun"
    assertEquals(run, reason("Save save = new Save(); save.run();"))
    assertNull(reason("Save save = new Save(); save.run(); save.runTaskTimer(this, 0, 20);"))
    assertNull(
        reason("Save save = new Save(); save.run(); scheduler().runTaskTimer(this, save, 0, 20);")
    )
    assertNull(
        reasonFor(
            """
            class Shop extends JavaPlugin implements Runnable {
              public void onEnable() { run(); scheduler().runTaskTimer(this, this, 0, 20); }
              public void run() { f("BEFORE"); }
              $F
            }
            """
        )
    )
  }

  @Test
  fun `a command that a helper of its own calls, too`() {
    assertNull(
        reasonFor(
            """
            class Shop extends JavaPlugin implements CommandExecutor {
              public boolean onCommand(String[] args) { f("BEFORE"); return again(args); }
              boolean again(String[] args) { return args == null || onCommand(null); }
              public void onEnable() { again(null); }
              $F
            }
            """
        )
    )
    assertNull(
        reasonFor(
            """
            class Shop extends JavaPlugin {
              public void onEnable() { setExecutor(new Sell()); new Sell().onCommand(null); }
            }
            """,
            """
            class Sell implements CommandExecutor {
              public boolean onCommand(String[] args) { return f("BEFORE") > 0; }
              $F
            }
            """,
        )
    )
  }

  @Test
  fun `a loop in a thread, however far from where it began`() {
    fun reason(start: String, more: String = "") =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              boolean isOpen;
              public void onEnable() { poll(); loop(); $start }
              void loop() { while (isOpen) poll(); }
              void poll() { f("BEFORE"); }
              $more
              $F
            }
            """,
        )
    val poll = "poll changed on Shop — it only runs from onEnable, which won't rerun"
    assertEquals(poll, reason(""))
    assertNull(reason("new Thread(() -> loop()).start();"))
    assertEquals(poll, reason("new Thread(() -> { while (true); }).start();"))
    val async = "void async(Runnable task) { scheduler().runTaskAsynchronously(this, task); }"
    assertNull(reason("async(() -> { while (true) poll(); });", async))
    assertEquals(
        poll,
        reason("sync(() -> loop());", async.replace("async", "sync").replace("Asynchronously", "")),
    )
  }

  @Test
  fun `a reference to a method of an interface calls whoever is behind it`() {
    fun reason(caller: String) =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              List<Runnable> hooks;
              Runnable[] first = { () -> load() };
              public void onEnable() { load(); $caller }
              void load() { f("BEFORE"); }
              $F
            }
            """
        )
    val load = "load changed on Shop — it only runs from onEnable, which won't rerun"
    assertEquals(load, reason("hooks.forEach(Runnable::run);"))
    assertNull(reason("} @EventHandler void onJoin(Object event) { hooks.forEach(Runnable::run);"))
  }

  @Test
  fun `a method that a class has from another one than the interface`() {
    fun reason(start: String, more: String = "") =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              Part part = new Boats();
              public void onEnable() { $start }
              $more
            }
            """,
            "interface Part { void load(); }",
            """class Base { public void load() { f("BEFORE"); } $F }""",
            "class Boats extends Base implements Part { }",
        )
    val load = "load changed on Base — it only runs from onEnable, which won't rerun"
    assertEquals(load, reason("part.load();"))
    val command = "@EventHandler void onJoin(Object event) { part.load(); }"
    assertNull(reason("new Boats().load();", command))
  }

  @Test
  fun `what a shutdown hook runs has yet to come`() {
    fun reason(start: String) =
        reasonFor(
            """
            class Shop extends JavaPlugin {
              public void onEnable() { $start }
              void save() { f("BEFORE"); }
              $F
            }
            """
        )
    val hook = "Runtime.getRuntime().addShutdownHook"
    assertNull(reason("$hook(new Thread(() -> save()));"))
    assertNull(reason("Thread end = new Thread(this::save); $hook(end);"))
    assertNull(reason("atEnd(this::save); } void atEnd(Runnable last) { $hook(new Thread(last));"))
    assertEquals(
        "save changed on Shop — it only runs from onEnable, which won't rerun",
        reason("$hook(new Thread(() -> f(null))); new Thread(this::save).start();"),
    )
  }

  @Test
  fun `classes that are above each other don't hold it up`() {
    fun type(name: String, above: String) =
        ClassNode().apply {
          this.name = name
          superName = above
          methods.add(
              MethodNode(0, "on$name", "()V", null, null).apply {
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, name, "gone", "()V", false)
              }
          )
        }
    val classes = listOf(type("Hen", "Egg"), type("Egg", "Hen"))
    val graph =
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            ThrowingSupplier { CallGraph(classes, "shop/Shop") },
        )
    assertNull(graph.onlyFrom("Hen", classes.first().methods.first()))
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
}
