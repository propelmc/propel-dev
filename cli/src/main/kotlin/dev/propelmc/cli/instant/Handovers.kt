package dev.propelmc.cli.instant

import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.BasicInterpreter
import org.objectweb.asm.tree.analysis.BasicValue

/**
 * What a [method] of the class [owner] hands to those that it calls. To follow its values takes
 * time, so that is only done if it makes a lambda or an object of a type that [matters].
 */
internal class Handovers(owner: String, method: MethodNode, matters: (String) -> Boolean) {
  /**
   * An object, or an array of such, and the instructions of the method that it can be [from]. Null
   * is among them if it can be one that the method has not made: from a field, or a parameter.
   */
  class Argument(declared: String, val from: Set<AbstractInsnNode?>) {
    private val arrays = from.filter { it?.opcode == Opcodes.ANEWARRAY }

    /** What it is said to be. The array for a `T...` knows it better than the parameter. */
    val types = arrays.map { (it as TypeInsnNode).desc } + declared

    val lambdas = from.filterIsInstance<InvokeDynamicInsnNode>()

    /** The classes that it is a new object of. */
    val new = from.filter { it?.opcode == Opcodes.NEW }.map { (it as TypeInsnNode).desc }

    /** Whether nothing more than its type is known of it, or of what is in it. */
    val isOther = null in from || arrays.isNotEmpty()
  }

  private val code = method.instructions
  private val frames by lazy { Analyzer(Origins).analyze(owner, method) }

  /** If not, all that it hands over is taken to be from somewhere else. */
  private val isMaker = code.any {
    if (it is InvokeDynamicInsnNode) it.isLambda
    else it.opcode == Opcodes.NEW && matters((it as TypeInsnNode).desc)
  }

  /** Those to [call] that are objects, or none where the code never gets to. */
  fun to(call: MethodInsnNode): List<Argument> {
    val types = Type.getArgumentTypes(call.desc)
    val frame = if (isMaker) frames[code.indexOf(call)] ?: return emptyList() else null
    return types.indices
        .filter { types[it].sort >= Type.ARRAY }
        .map { at ->
          val type = types[at].run { if (sort == Type.ARRAY) elementType else this }
          Argument(type.internalName, stepsOf(frame?.getStack(frame.stackSize - types.size + at)))
        }
  }

  /** The `new` of the object whose method [call] is, or null if the method doesn't make it. */
  fun receiverOf(call: MethodInsnNode): TypeInsnNode? {
    if (!isMaker || call.opcode == Opcodes.INVOKESTATIC) return null
    val frame = frames[code.indexOf(call)] ?: return null
    val at = frame.stackSize - Type.getArgumentTypes(call.desc).size - 1
    val from = stepsOf(frame.getStack(at)).singleOrNull()
    return if (from?.opcode == Opcodes.NEW) from as TypeInsnNode else null
  }

  /** What the method has made at one of these [steps]. */
  private class Made(val steps: Set<AbstractInsnNode?>) : BasicValue(REFERENCE_VALUE.type) {
    override fun equals(other: Any?) = other is Made && other.steps == steps

    override fun hashCode() = steps.hashCode()
  }

  /** Has each value know where it was made, through variables and casts. */
  private object Origins : BasicInterpreter(ASM9) {
    override fun newOperation(step: AbstractInsnNode): BasicValue? =
        if (step.opcode == Opcodes.NEW) Made(setOf(step)) else super.newOperation(step)

    override fun unaryOperation(step: AbstractInsnNode, value: BasicValue): BasicValue? =
        when (step.opcode) {
          Opcodes.ANEWARRAY -> Made(setOf(step))
          Opcodes.CHECKCAST -> value
          else -> super.unaryOperation(step, value)
        }

    override fun naryOperation(step: AbstractInsnNode, values: List<BasicValue>): BasicValue? =
        if (step is InvokeDynamicInsnNode && step.isLambda) Made(setOf(step))
        else super.naryOperation(step, values)

    override fun merge(one: BasicValue, other: BasicValue): BasicValue {
      val isMade = one is Made || other is Made
      if (!isMade || !one.isReference || !other.isReference) return super.merge(one, other)
      return if (one == other) one else Made(stepsOf(one) + stepsOf(other))
    }
  }

  private companion object {
    fun stepsOf(value: BasicValue?): Set<AbstractInsnNode?> = (value as? Made)?.steps ?: ELSEWHERE

    val ELSEWHERE = setOf(null)
  }
}

/** Not what joins strings, for one. */
internal val InvokeDynamicInsnNode.isLambda
  get() = bsm.owner == "java/lang/invoke/LambdaMetafactory"
