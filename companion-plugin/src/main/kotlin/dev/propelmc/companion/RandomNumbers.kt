package dev.propelmc.companion

import java.security.SecureRandom
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

/**
 * Has a restored server draw random numbers of its own. The generators that are in the snapshot are
 * in every server restored from it, so each would draw the same numbers as the one before.
 *
 * That breaks more than dice. Minecraft draws an entity's id at random, so a new entity would get
 * the id that one of the last server has in the world that came from it, and Paper crashes over two
 * entities with one id.
 *
 * What asks the operating system, like `UUID.randomUUID()`, is fine without this: Propel sees to
 * that with each restore. So is a generator made after it, like any in the developer's plugin. The
 * threads that were waiting in a pool keep their own [ThreadLocalRandom] as it was.
 */
class RandomNumbers(
    private val logger: Logger,
    private val entityClass: String = "net.minecraft.world.entity.Entity",
    /** One draw from each generator that all of the JVM shares, and that nobody can seed. */
    private val shared: List<() -> Unit> = SHARED,
) {
  private val random = SecureRandom()
  private val renewed = AtomicBoolean()

  /**
   * Call it on the main thread, since one of the generators is that thread's. Only the first call
   * after a restore does something: Paper takes no second seed for [entityClass].
   */
  fun renew() {
    if (!renewed.compareAndSet(false, true)) return
    seedEntities()
    // What cannot be seeded can be moved on, by a number of draws that the next server won't
    // repeat.
    for (draw in shared) repeat(random.nextInt(MAX_DRAWS)) { draw() }
  }

  /** Paper has one generator for all entities, where Minecraft makes one for each. */
  private fun seedEntities() {
    try {
      val generator = Class.forName(entityClass).getField("SHARED_RANDOM").get(null)
      val setSeed = generator.javaClass.getMethod("setSeed", Long::class.javaPrimitiveType)
      setSeed.isAccessible = true // It is public, but its class is not.
      setSeed.invoke(generator, random.nextLong())
    } catch (e: ReflectiveOperationException) {
      logger.warning(
          "This server's entities may get the ids of earlier ones: " +
              "their random numbers could not be renewed ($e)"
      )
    }
  }

  private companion object {
    /** Takes some milliseconds at most. */
    const val MAX_DRAWS = 1 shl 18

    val SHARED =
        listOf<() -> Unit>(
            { ThreadLocalRandom.current().nextInt() }, // Kotlin's `Random` is this one, too.
            { Math.random() },
            { mutableListOf(1, 2).shuffle() },
        )
  }
}
