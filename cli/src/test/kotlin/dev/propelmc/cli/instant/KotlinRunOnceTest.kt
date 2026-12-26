package dev.propelmc.cli.instant

import java.io.File
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The same as [RunOnceTest] and [RunsAgainTest] for what kotlinc makes of a plugin. */
internal class KotlinRunOnceTest {

  private val name = "dev/propelmc/cli/instant/KotlinShop"
  private val classes =
      File(checkNotNull(javaClass.getResource("/$name.class")).toURI())
          .resolveSibling(".")
          .listFiles { it.name.startsWith("KotlinShop") }
          .orEmpty()
          .map { checkNotNull(Fingerprints.parse(it.readBytes())) }

  /** What alone leads to the methods of each name, as two classes can have the same one. */
  private val onlyFrom =
      CallGraph(classes, name).let { graph ->
        classes
            .flatMap { type -> type.methods.map { it.name to graph.onlyFrom(type.name, it) } }
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.toSet() }
      }

  private fun check(from: String?, vararg methods: String) =
      assertEquals(methods.associateWith { setOf(from) }, onlyFrom.filterKeys(methods::contains))

  @Test
  fun `objects, default arguments and lambdas`() {
    check("onEnable", "load", "load\$default", "read", "onEnable\$lambda$0")
    check("a static initializer", "first")
    check("the plugin's constructor", "_init_\$lambda$0")
    check(null, "onEnable\$lambda$2", "refresh", "price")
  }

  @Test
  fun `a companion's method, which @JvmStatic only marks for the compiler`() {
    // Kotlin calls the companion's. The other one is for Java, and nobody calls that here.
    assertEquals(setOf("onEnable", null), onlyFrom["register"])
  }

  @Test
  fun `a suspend function, which goes on from a class of its own`() {
    check("onEnableAsync", "loadAll", "loadMore")
  }

  @Test
  fun `a value that is made as somebody first asks for it`() {
    check("the plugin's constructor", "readAll", "all_delegate\$lambda$0")
  }
}

/** As much of a plugin in Kotlin as [KotlinRunOnceTest] needs. */
@Suppress("unused")
internal class KotlinShop(private val scheduler: ScheduledExecutorService) {
  private val all by lazy { readAll() }

  init {
    scheduler.execute { readAll() }
  }

  fun onEnable() {
    load()
    Prices.read()
    register(this)
    listOf(1).stream().map { it + 1 }.toList()
    scheduler.scheduleAtFixedRate({ refresh() }, 0, 1, TimeUnit.SECONDS)
    check(all > 0)
  }

  suspend fun onEnableAsync() {
    loadAll()
  }

  private suspend fun loadAll(): Int = loadMore() + loadMore()

  private suspend fun loadMore(): Int = suspendCoroutine { it.resume(1) } + 1

  private fun readAll() = System.nanoTime()

  private fun load(name: String = "prices.yml") = name.length

  private fun refresh() = Prices.price()

  object Prices {
    private val all = first()

    private fun first() = System.nanoTime()

    fun read() = all

    fun price() = all
  }

  companion object {
    @JvmStatic fun register(shop: KotlinShop) = shop.hashCode()
  }
}
