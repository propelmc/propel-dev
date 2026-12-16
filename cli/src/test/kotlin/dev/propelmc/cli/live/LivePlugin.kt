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
 * server draws the random numbers of another. It depends on another plugin, which reads its data as
 * early as a plugin can:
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
  private const val CONFIG = "org/bukkit/configuration/file/FileConfiguration"
  private const val PLUGIN = "org/bukkit/plugin/java/JavaPlugin"
  private const val BLOCK = "org/bukkit/block/Block"
  private const val MATERIAL = "org/bukkit/Material"
  private const val ENTITY = "org/bukkit/entity/Entity"
  private const val ENTITY_TYPE = "org/bukkit/entity/EntityType"
  private const val RANDOM = "java/util/concurrent/ThreadLocalRandom"

  fun write(jar: Path): Path =
      write(jar, NAME, "depend: [$LIBRARY]\n") {
        method("onEnable") {
          swapBlock(WORLD, FOUND)
          swapBlock(NETHER, FOUND_IN_NETHER)
          spawnEntity()
          throwDice()
          saveThatItWasEnabled()
        }
      }

  fun writeLibrary(jar: Path): Path =
      write(jar, LIBRARY) {
        method("onLoad") {
          ownCall("getLogger", "()Ljava/util/logging/Logger;")
          visitLdcInsn(LIBRARY_KNEW)
          ownCall("getConfig", "()L$CONFIG;")
          visitLdcInsn("enabled")
          call(CONFIG, "get", "(Ljava/lang/String;)Ljava/lang/Object;")
          val valueOf = "(Ljava/lang/Object;)Ljava/lang/String;"
          visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "valueOf", valueOf, false)
          logBoth()
        }
        method("onEnable") { saveThatItWasEnabled() }
      }

  fun mainClassOf(name: String) = "dev.propelmc.live.$name"

  private fun write(jar: Path, name: String, yml: String = "", body: ClassWriter.() -> Unit): Path {
    Files.createDirectories(jar.parent)
    JarOutputStream(Files.newOutputStream(jar)).use { out ->
      fun entry(name: String, content: ByteArray) {
        // At the same time in every run, or each would need another snapshot.
        out.putNextEntry(JarEntry(name).apply { time = 0 })
        out.write(content)
      }
      entry("${mainClassOf(name).replace('.', '/')}.class", classFile(name, body))
      val start = "name: $name\nmain: ${mainClassOf(name)}\nversion: '1.0'\napi-version: '1.21'\n"
      entry("plugin.yml", (start + yml).toByteArray())
    }
    return jar
  }

  private fun classFile(name: String, body: ClassWriter.() -> Unit): ByteArray {
    val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
    val internalName = mainClassOf(name).replace('.', '/')
    writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, PLUGIN, null)
    writer.method("<init>") {
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, PLUGIN, "<init>", "()V", false)
    }
    writer.body()
    writer.visitEnd()
    return writer.toByteArray()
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
