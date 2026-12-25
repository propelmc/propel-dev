package dev.propelmc.cli.instant

import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.MethodInsnNode

/** The methods that [code] calls in loops, or makes lambdas of there. Without those over a list. */
internal fun callsInLoops(code: InsnList): List<MethodId> {
  val loops =
      code.filterIsInstance<JumpInsnNode>().filterNot(::isOverList).map {
        code.indexOf(it.label)..code.indexOf(it)
      } // Empty for a jump ahead.
  return code
      .filter { step -> loops.any { code.indexOf(step) in it } }
      .flatMap { step ->
        when (step) {
          is MethodInsnNode -> listOf(MethodId(step.owner, step.name, step.desc))
          is InvokeDynamicInsnNode ->
              step.bsmArgs.filterIsInstance<Handle>().map { MethodId(it.owner, it.name, it.desc) }
          else -> emptyList()
        }
      }
}

/** Whether the loop that [jump] closes ends by itself: it counts, or asks an iterator first. */
private fun isOverList(jump: JumpInsnNode): Boolean {
  val before = generateSequence(jump.previous, AbstractInsnNode::getPrevious).find { it.isCode }
  val first = generateSequence(jump.label.next, AbstractInsnNode::getNext).filter { it.isCode }
  return before?.opcode == Opcodes.IINC ||
      first.take(2).any { it is MethodInsnNode && it.owner == "java/util/Iterator" }
}

/** Not a label, a line number or a frame. */
private val AbstractInsnNode.isCode
  get() = opcode >= 0
