package dev.propelmc.cli.live

import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * A plugin for a real server, put together here because the CLI knows nothing of Paper. This is
 * what it does:
 * ```java
 * public void onEnable() {
 *   Block block = getServer().getWorld(WORLD).getBlockAt(0, 100, 0);
 *   getLogger().info("The block was ".concat(block.getType().toString()));
 *   block.setType(Material.GOLD_BLOCK);
 *   // The same once more in the NETHER.
 *   Entity entity = block.getWorld().spawnEntity(block.getLocation(), EntityType.ARMOR_STAND);
 *   getLogger().info("The entity's id is ".concat(entity.getUniqueId().toString()));
 *   entity.remove(); // Each entity that the next server finds would draw an id, too.
 *   int dice = ThreadLocalRandom.current().nextInt();
 *   getLogger().info("The dice show ".concat(Integer.toString(dice)));
 *   getConfig().set("enabled", "yes");
 *   saveConfig();
 * }
 * ```
 *
 * So it fails without its world, and shows whether its world and its data are kept, and whether one
 * server draws the random numbers of another. In its `onLoad` it says whether the library runs, as
 * no plugin does by then when Paper starts. It depends on that other plugin, which reads its data
 * as early as a plugin can:
 * ```java
 * public void onLoad() {
 *   getLogger().info("The library knew ".concat(String.valueOf(getConfig().get("enabled"))));
 * }
 *
 * public void onEnable() {
 *   getConfig().set("enabled", "yes");
 *   saveConfig();
 * }
 * ```
 *
 * The library also says in its constructor whether [EARLY] is still open, which that one is from
 * its own constructor to its `onLoad`. Many plugins take the parts of others in that time only.
 */
internal object LivePlugin {
  const val NAME = "LiveTest"
  const val WORLD = "world"
  const val FOUND = "The block was "
  const val NETHER = "_propel_void_nether"
  const val FOUND_IN_NETHER = "The nether's block was "
  const val ENTITY_ID = "The entity's id is "
  const val DICE = "The dice show "
  const val LIBRARY = "LiveLibrary"
  const val LIBRARY_KNEW = "The library knew "
  const val EARLY = "LiveEarly"
  const val ADDON = "LiveAddon"
  const val WHILE_OPEN = "The library came while it was open: "
  const val LOADED_WITH = "Loaded, and the other one runs: "
  private const val OPEN = "propel.live.open"

  /** What [EARLY] and [ADDON] say after their names: what their data has, and then the world. */
  const val KNEW = " knew "
  const val FINDS = " finds "
  const val STARTER = "LiveStarter"
  const val STARTER_KNOWS = "The starter knows "
  const val GOODBYE = "Goodbye from build "
  private const val MAPPED =
      "Manifest-Version: 1.0\r\npaperweight-mappings-namespace: mojang\r\n\r\n"
  private const val MANAGER = "org/bukkit/plugin/PluginManager"
  private const val ANY_PLUGIN = "org/bukkit/plugin/Plugin"
  private const val CONFIG = "org/bukkit/configuration/file/FileConfiguration"
  private const val PLUGIN = "org/bukkit/plugin/java/JavaPlugin"
  private const val BLOCK = "org/bukkit/block/Block"
  private const val MATERIAL = "org/bukkit/Material"
  private const val ENTITY = "org/bukkit/entity/Entity"
  private const val ENTITY_TYPE = "org/bukkit/entity/EntityType"
  private const val RANDOM = "java/util/concurrent/ThreadLocalRandom"

  /** The `plugin.yml` of the project's plugin. */
  val yml = ymlOf(NAME, "depend: [$LIBRARY]\n")

  fun write(jar: Path): Path =
      write(jar, NAME, "depend: [$LIBRARY]\n") {
        method("onLoad") { logWhetherItRuns(LIBRARY) }
        method("onEnable") { everything() }
      }

  /**
   * The same as a class in a [directory], as Gradle leaves it, which also says what [STARTER] finds
   * in its config. It takes leave with [goodbye], which makes for another method body, and has
   * methods of no use with the names [others], which make for another class.
   */
  fun writeClass(directory: Path, goodbye: String, others: List<String> = emptyList()) {
    val bytes =
        classFile(NAME) {
          method("onLoad") { logWhetherItRuns(LIBRARY) }
          method("onEnable") {
            everything()
            logConfigOf(STARTER, STARTER_KNOWS)
          }
          // It never patches this one, only what it calls.
          method("onDisable") {
            visitVarInsn(Opcodes.ALOAD, 0)
            call(mainClassOf(NAME).replace('.', '/'), "takeLeave", "()V")
          }
          method("takeLeave") {
            ownCall("getLogger", "()Ljava/util/logging/Logger;")
            visitLdcInsn(GOODBYE)
            visitLdcInsn(goodbye)
            logBoth()
          }
          for (name in others) method(name) {}
        }
    val file = directory.resolve("${mainClassOf(NAME).replace('.', '/')}.class")
    Files.createDirectories(file.parent)
    Files.write(file, bytes)
  }

  private fun MethodVisitor.everything() {
    swapBlock(WORLD, FOUND)
    swapBlock(NETHER, FOUND_IN_NETHER)
    spawnEntity()
    throwDice()
    saveThatItWasEnabled()
  }

  /**
   * A plugin that starts before the worlds do, and that is there for Paper as for Bukkit. [version]
   * makes it another one. If it [needsToStart] with the server, it fails in one that has worlds:
   * ```java
   * public void onEnable() { int worlds = new int[1][getServer().getWorlds().size()]; }
   * ```
   */
  fun writeStarter(jar: Path, version: String, needsToStart: Boolean = false): Path =
      write(
          jar,
          STARTER,
          "load: STARTUP\n",
          isMapped = true,
          others =
              mapOf(
                  "version.txt" to version,
                  "paper-plugin.yml" to ymlOf(STARTER, "load: STARTUP\n"),
              ),
      ) {
        method("onEnable") {
          if (needsToStart) {
            visitInsn(Opcodes.ICONST_1)
            visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT)
            ownCall("getServer", "()Lorg/bukkit/Server;")
            apiCall("org/bukkit/Server", "getWorlds", "()Ljava/util/List;")
            apiCall("java/util/List", "size", "()I")
            visitInsn(Opcodes.IALOAD)
            visitInsn(Opcodes.POP)
          }
        }
      }

  /** [isMapped]: whether it says that its names are Mojang's, so that no Paper translates it. */
  fun writeLibrary(
      jar: Path,
      yml: String = "",
      isMapped: Boolean = false,
      others: Map<String, String> = emptyMap(),
  ): Path =
      write(jar, LIBRARY, yml, isMapped, others, constructor = { logWhetherItIsOpen() }) {
        method("onLoad") { logWhetherItWasEnabled(LIBRARY_KNEW) }
        method("onEnable") { saveThatItWasEnabled() }
      }

  /**
   * One with an early start, for Paper as for Bukkit and without a word on its names, and one that
   * cannot do without the project's:
   * ```java
   * public void onEnable() {
   *   getLogger().info("LiveEarly finds ".concat(String.valueOf(getServer().getWorld(WORLD))));
   *   getConfig().set("enabled", "yes");
   *   saveConfig();
   * }
   * ```
   */
  fun writeOthers(early: Path, addon: Path) {
    val yml = "load: STARTUP\n"
    val both = mapOf("paper-plugin.yml" to ymlOf(EARLY, yml))
    write(early, EARLY, yml, isMapped = false, both, constructor = { setOpen("yes") }) {
      lookAround(EARLY) { setOpen("not any more") }
    }
    write(addon, ADDON, "depend: [$NAME]\n", isMapped = true) {
      lookAround(ADDON) { logWhetherItRuns(NAME) }
    }
  }

  private fun ClassWriter.lookAround(name: String, onLoad: MethodVisitor.() -> Unit) {
    method("onLoad") {
      logWhetherItWasEnabled("$name$KNEW")
      onLoad()
    }
    method("onEnable") {
      ownCall("getLogger", "()Ljava/util/logging/Logger;")
      visitLdcInsn("$name$FINDS")
      ownCall("getServer", "()Lorg/bukkit/Server;")
      visitLdcInsn(WORLD)
      apiCall("org/bukkit/Server", "getWorld", "(Ljava/lang/String;)Lorg/bukkit/World;")
      textOfObject()
      logBoth()
      saveThatItWasEnabled()
    }
  }

  fun mainClassOf(name: String) = "dev.propelmc.live.$name"

  private fun ymlOf(name: String, more: String) =
      "name: $name\nmain: ${mainClassOf(name)}\nversion: '1.0'\napi-version: '1.21'\n$more"

  private fun write(
      jar: Path,
      name: String,
      yml: String = "",
      isMapped: Boolean = false,
      others: Map<String, String> = emptyMap(),
      constructor: MethodVisitor.() -> Unit = {},
      body: ClassWriter.() -> Unit,
  ): Path {
    Files.createDirectories(jar.parent)
    JarOutputStream(Files.newOutputStream(jar)).use { out ->
      fun entry(name: String, content: ByteArray) {
        // At the same time in every run, or each would need another snapshot.
        out.putNextEntry(JarEntry(name).apply { time = 0 })
        out.write(content)
      }
      if (isMapped) entry("META-INF/MANIFEST.MF", MAPPED.toByteArray())
      entry("${mainClassOf(name).replace('.', '/')}.class", classFile(name, constructor, body))
      entry("plugin.yml", ymlOf(name, yml).toByteArray())
      for ((path, text) in others) entry(path, text.toByteArray())
    }
    return jar
  }

  private fun classFile(
      name: String,
      constructor: MethodVisitor.() -> Unit = {},
      body: ClassWriter.() -> Unit,
  ): ByteArray {
    val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
    val internalName = mainClassOf(name).replace('.', '/')
    writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, PLUGIN, null)
    writer.method("<init>") {
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, PLUGIN, "<init>", "()V", false)
      constructor()
    }
    writer.body()
    writer.visitEnd()
    return writer.toByteArray()
  }

  /** In a system property, which is all that two plugins of this kind share. */
  private fun MethodVisitor.setOpen(answer: String) {
    visitLdcInsn(OPEN)
    visitLdcInsn(answer)
    val setProperty = "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"
    visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "setProperty", setProperty, false)
    visitInsn(Opcodes.POP)
  }

  private fun MethodVisitor.logWhetherItIsOpen() {
    ownCall("getLogger", "()Ljava/util/logging/Logger;")
    visitLdcInsn(WHILE_OPEN)
    visitLdcInsn(OPEN)
    val getProperty = "(Ljava/lang/String;)Ljava/lang/String;"
    visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperty", getProperty, false)
    textOfObject()
    logBoth()
  }

  private fun MethodVisitor.logWhetherItRuns(name: String) {
    ownCall("getLogger", "()Ljava/util/logging/Logger;")
    visitLdcInsn(LOADED_WITH)
    ownCall("getServer", "()Lorg/bukkit/Server;")
    apiCall("org/bukkit/Server", "getPluginManager", "()L$MANAGER;")
    visitLdcInsn(name)
    apiCall(MANAGER, "getPlugin", "(Ljava/lang/String;)L$ANY_PLUGIN;")
    apiCall(ANY_PLUGIN, "isEnabled", "()Z")
    val valueOf = "(Z)Ljava/lang/String;"
    visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "valueOf", valueOf, false)
    logBoth()
  }

  private fun MethodVisitor.logWhetherItWasEnabled(text: String) {
    ownCall("getLogger", "()Ljava/util/logging/Logger;")
    visitLdcInsn(text)
    ownCall("getConfig", "()L$CONFIG;")
    visitLdcInsn("enabled")
    call(CONFIG, "get", "(Ljava/lang/String;)Ljava/lang/Object;")
    textOfObject()
    logBoth()
  }

  private fun MethodVisitor.saveThatItWasEnabled() {
    ownCall("getConfig", "()L$CONFIG;")
    visitLdcInsn("enabled")
    visitLdcInsn("yes")
    call(CONFIG, "set", "(Ljava/lang/String;Ljava/lang/Object;)V")
    ownCall("saveConfig", "()V")
  }

  /** Logs the two strings on the stack as one, with the logger that is below them. */
  private fun MethodVisitor.logBoth() {
    call("java/lang/String", "concat", "(Ljava/lang/String;)Ljava/lang/String;")
    call("java/util/logging/Logger", "info", "(Ljava/lang/String;)V")
  }

  /** Says which block is at one place in [world], and puts gold there. */
  private fun MethodVisitor.swapBlock(world: String, found: String) {
    ownCall("getServer", "()Lorg/bukkit/Server;")
    visitLdcInsn(world)
    apiCall("org/bukkit/Server", "getWorld", "(Ljava/lang/String;)Lorg/bukkit/World;")
    visitInsn(Opcodes.ICONST_0)
    visitIntInsn(Opcodes.BIPUSH, 100)
    visitInsn(Opcodes.ICONST_0)
    apiCall("org/bukkit/World", "getBlockAt", "(III)L$BLOCK;")
    visitVarInsn(Opcodes.ASTORE, 1)

    ownCall("getLogger", "()Ljava/util/logging/Logger;")
    visitLdcInsn(found)
    visitVarInsn(Opcodes.ALOAD, 1)
    apiCall(BLOCK, "getType", "()L$MATERIAL;")
    call("java/lang/Object", "toString", "()Ljava/lang/String;")
    logBoth()

    visitVarInsn(Opcodes.ALOAD, 1)
    visitFieldInsn(Opcodes.GETSTATIC, MATERIAL, "GOLD_BLOCK", "L$MATERIAL;")
    apiCall(BLOCK, "setType", "(L$MATERIAL;)V")
  }

  /** Says which id an entity gets that is spawned at the place in the last local variable. */
  private fun MethodVisitor.spawnEntity() {
    visitVarInsn(Opcodes.ALOAD, 1)
    apiCall(BLOCK, "getWorld", "()Lorg/bukkit/World;")
    visitVarInsn(Opcodes.ALOAD, 1)
    apiCall(BLOCK, "getLocation", "()Lorg/bukkit/Location;")
    visitFieldInsn(Opcodes.GETSTATIC, ENTITY_TYPE, "ARMOR_STAND", "L$ENTITY_TYPE;")
    val spawn = "(Lorg/bukkit/Location;L$ENTITY_TYPE;)L$ENTITY;"
    apiCall("org/bukkit/World", "spawnEntity", spawn)
    visitVarInsn(Opcodes.ASTORE, 2)

    ownCall("getLogger", "()Ljava/util/logging/Logger;")
    visitLdcInsn(ENTITY_ID)
    visitVarInsn(Opcodes.ALOAD, 2)
    apiCall(ENTITY, "getUniqueId", "()Ljava/util/UUID;")
    call("java/util/UUID", "toString", "()Ljava/lang/String;")
    logBoth()

    visitVarInsn(Opcodes.ALOAD, 2)
    apiCall(ENTITY, "remove", "()V")
  }

  /** Says what the plugin called [name] has as its `greeting`. */
  private fun MethodVisitor.logConfigOf(name: String, text: String) {
    ownCall("getLogger", "()Ljava/util/logging/Logger;")
    visitLdcInsn(text)
    ownCall("getServer", "()Lorg/bukkit/Server;")
    apiCall("org/bukkit/Server", "getPluginManager", "()L$MANAGER;")
    visitLdcInsn(name)
    apiCall(MANAGER, "getPlugin", "(Ljava/lang/String;)L$ANY_PLUGIN;")
    apiCall(ANY_PLUGIN, "getConfig", "()L$CONFIG;")
    visitLdcInsn("greeting")
    call(CONFIG, "get", "(Ljava/lang/String;)Ljava/lang/Object;")
    textOfObject()
    logBoth()
  }

  private fun MethodVisitor.textOfObject() =
      visitMethodInsn(
          Opcodes.INVOKESTATIC,
          "java/lang/String",
          "valueOf",
          "(Ljava/lang/Object;)Ljava/lang/String;",
          false,
      )

  private fun MethodVisitor.throwDice() {
    ownCall("getLogger", "()Ljava/util/logging/Logger;")
    visitLdcInsn(DICE)
    visitMethodInsn(Opcodes.INVOKESTATIC, RANDOM, "current", "()L$RANDOM;", false)
    call(RANDOM, "nextInt", "()I")
    val toString = "(I)Ljava/lang/String;"
    visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "toString", toString, false)
    logBoth()
  }

  private fun ClassWriter.method(name: String, body: MethodVisitor.() -> Unit) {
    val method = visitMethod(Opcodes.ACC_PUBLIC, name, "()V", null, null)
    method.visitCode()
    method.body()
    method.visitInsn(Opcodes.RETURN)
    method.visitMaxs(0, 0)
    method.visitEnd()
  }

  private fun MethodVisitor.ownCall(name: String, descriptor: String) {
    visitVarInsn(Opcodes.ALOAD, 0)
    call(PLUGIN, name, descriptor)
  }

  private fun MethodVisitor.call(owner: String, name: String, descriptor: String) =
      visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, name, descriptor, false)

  /** Everything of Bukkit's that is used here is an interface, but for the plugin itself. */
  private fun MethodVisitor.apiCall(owner: String, name: String, descriptor: String) =
      visitMethodInsn(Opcodes.INVOKEINTERFACE, owner, name, descriptor, true)
}
