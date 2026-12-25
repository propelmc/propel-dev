package dev.propelmc.companion

import java.io.File
import java.net.URLClassLoader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Handle
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.TypeInsnNode

/**
 * The companion is compiled against the API of one Paper, and runs on older and newer ones. What
 * such a one does not have fails only as it is called, and then the CLI waits for an answer that
 * never comes. So all of it is looked up in the APIs that the build script names.
 */
class OtherPapersTest {

  /** What not all of them have, with who uses it and has a way without it. */
  private val dealtWith =
      setOf(
          "org/bukkit/World.save(Z)V in WorldSaver.flush",
          "org/bukkit/Server.setRespawnWorld(Lorg/bukkit/World;)V in " +
              "WorldRefresher.makeRespawnWorld",
          "org/bukkit/plugin/PluginManager.loadPlugins([Ljava/io/File;)[Lorg/bukkit/plugin/Plugin; " +
              "in LatePlugins.load",
          // DevWorldRouter only makes one of these where there is such an event.
          "io/papermc/paper/event/player/AsyncPlayerSpawnLocationEvent in " +
              "DevWorldSpawnListener.onSpawn",
      )

  @Test
  fun `whatever the companion calls is there, or somebody can do without it`() {
    val uses =
        checkNotNull(File("build/classes/kotlin/main").takeIf { it.isDirectory })
            .walk()
            .filter { it.extension == "class" }
            .flatMap {
              usesOf(ClassNode().also { node -> ClassReader(it.readBytes()).accept(node, 0) })
            }
            .filterNot { use -> OURS.any(use.owner::startsWith) }
            .toSet()
    val papers = System.getProperties().stringPropertyNames().filter { it.startsWith(PREFIX) }
    assertTrue(papers.size > 1, "the build script names them")

    val missing = papers.associateWith { paper ->
      val api = Api(System.getProperty(paper).split(File.pathSeparator).map(::File))
      uses.filterNot(api::has).map { it.toString() }.toSet()
    }

    for ((paper, names) in missing) assertEquals(emptySet<String>(), names - dealtWith, paper)
    assertEquals(dealtWith, missing.values.flatten().toSet(), "all of these are still needed")
  }

  /** A class, or with a [member] one of its methods or fields, that is used [by] one of ours. */
  private data class Use(val owner: String, val member: String?, val by: String) {
    override fun toString() = listOfNotNull(owner, member).joinToString(".") + " in $by"
  }

  private fun usesOf(node: ClassNode): List<Use> {
    val name = node.name.substringAfterLast('/')
    val declared = listOfNotNull(node.superName) + node.interfaces
    return classes(
        declared.map(Type::getObjectType) + node.fields.map { Type.getType(it.desc) },
        name,
    ) +
        node.methods.flatMap { method ->
          val by = "$name.${method.name}"
          val caught = method.tryCatchBlocks.mapNotNull { it.type }.map(Type::getObjectType)
          classes(caught + Type.getMethodType(method.desc), by) +
              method.instructions.flatMap { usesOf(it, by) }
        }
  }

  private fun usesOf(instruction: AbstractInsnNode, by: String): List<Use> =
      when (instruction) {
        is MethodInsnNode -> instruction.run { member(owner, name, desc, by) }
        is FieldInsnNode -> instruction.run { member(owner, name, ":$desc", by) }
        is TypeInsnNode -> classes(listOf(Type.getObjectType(instruction.desc)), by)
        is LdcInsnNode -> classes(listOfNotNull(instruction.cst as? Type), by)
        is InvokeDynamicInsnNode ->
            classes(listOf(Type.getMethodType(instruction.desc)), by) +
                instruction.bsmArgs.filterIsInstance<Handle>().flatMap {
                  member(it.owner, it.name, it.desc, by)
                }
        else -> emptyList()
      }

  private fun member(owner: String, name: String, desc: String, by: String): List<Use> {
    if (owner.startsWith("[")) return emptyList() // clone() of an array.
    return classes(listOf(Type.getObjectType(owner), Type.getType(desc.removePrefix(":"))), by) +
        Use(owner, name + desc, by)
  }

  private fun classes(types: List<Type>, by: String): List<Use> =
      types
          .flatMap {
            if (it.sort == Type.METHOD) it.argumentTypes.toList() + it.returnType else listOf(it)
          }
          .map { if (it.sort == Type.ARRAY) it.elementType else it }
          .filter { it.sort == Type.OBJECT }
          .map { Use(it.internalName, null, by) }

  /** What a server has whose API is [jars], next to Java itself. */
  private class Api(jars: List<File>) {
    private val loader =
        URLClassLoader(
            jars.map { it.toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        )
    private val classes = mutableMapOf<String, ClassNode?>()

    /** One of a class that is missing is not missing itself. */
    fun has(use: Use): Boolean =
        if (use.member == null) find(use.owner) != null
        else find(use.owner) == null || has(use.owner, use.member)

    private fun has(owner: String, member: String): Boolean {
      val node = find(owner) ?: return false
      return node.methods.any { it.name + it.desc == member } ||
          node.fields.any { "${it.name}:${it.desc}" == member } ||
          (listOfNotNull(node.superName) + node.interfaces).any { has(it, member) }
    }

    private fun find(name: String): ClassNode? =
        classes.getOrPut(name) {
          loader.getResourceAsStream("$name.class")?.use { input ->
            ClassNode().also { ClassReader(input).accept(it, ClassReader.SKIP_CODE) }
          }
        }
  }

  private companion object {
    const val PREFIX = "paperApi."

    /** Comes in the companion's own jar. */
    val OURS = listOf("dev/propelmc/", "kotlin/", "com/google/gson/")
  }
}
