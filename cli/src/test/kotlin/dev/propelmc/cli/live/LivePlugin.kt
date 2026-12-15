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
 *   getConfig().set("enabled", "yes");
 *   saveConfig();
 * }
 * ```
 *
 * So it fails without its world, and shows whether its world and its data are kept.
 */
internal object LivePlugin {
  const val NAME = "LiveTest"
  const val WORLD = "world"
  const val FOUND = "The block was "
  const val NETHER = "_propel_void_nether"
  const val FOUND_IN_NETHER = "The nether's block was "
  private const val CLASS = "dev/propelmc/live/LiveTest"
  private const val PLUGIN = "org/bukkit/plugin/java/JavaPlugin"
  private const val BLOCK = "org/bukkit/block/Block"
  private const val MATERIAL = "org/bukkit/Material"

  fun write(jar: Path): Path {
    Files.createDirectories(jar.parent)
    JarOutputStream(Files.newOutputStream(jar)).use { out ->
      out.putNextEntry(JarEntry("$CLASS.class"))
      out.write(classFile())
      out.putNextEntry(JarEntry("plugin.yml"))
      val yml =
          "name: $NAME\nmain: ${CLASS.replace('/', '.')}\nversion: '1.0'\napi-version: '1.21'\n"
      out.write(yml.toByteArray())
    }
    return jar
  }

  private fun classFile(): ByteArray {
    val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
    writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, CLASS, null, PLUGIN, null)
    writer.method("<init>") {
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, PLUGIN, "<init>", "()V", false)
    }
    writer.method("onEnable") {
      swapBlock(WORLD, FOUND)
      swapBlock(NETHER, FOUND_IN_NETHER)

      val config = "org/bukkit/configuration/file/FileConfiguration"
      ownCall("getConfig", "()L$config;")
      visitLdcInsn("enabled")
      visitLdcInsn("yes")
      call(config, "set", "(Ljava/lang/String;Ljava/lang/Object;)V")
      ownCall("saveConfig", "()V")
    }
    writer.visitEnd()
    return writer.toByteArray()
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
    call("java/lang/String", "concat", "(Ljava/lang/String;)Ljava/lang/String;")
    call("java/util/logging/Logger", "info", "(Ljava/lang/String;)V")

    visitVarInsn(Opcodes.ALOAD, 1)
    visitFieldInsn(Opcodes.GETSTATIC, MATERIAL, "GOLD_BLOCK", "L$MATERIAL;")
    apiCall(BLOCK, "setType", "(L$MATERIAL;)V")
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
    call(CLASS, name, descriptor)
  }

  private fun MethodVisitor.call(owner: String, name: String, descriptor: String) =
      visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, name, descriptor, false)

  /** Everything of Bukkit's that is used here is an interface, but for the plugin itself. */
  private fun MethodVisitor.apiCall(owner: String, name: String, descriptor: String) =
      visitMethodInsn(Opcodes.INVOKEINTERFACE, owner, name, descriptor, true)
}
