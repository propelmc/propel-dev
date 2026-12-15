package dev.propelmc.companion

import java.lang.instrument.ClassDefinition
import java.lang.instrument.Instrumentation
import java.lang.instrument.UnmodifiableClassException
import java.net.JarURLConnection
import java.net.URL
import java.net.URLClassLoader
import java.util.Base64
import java.util.logging.Logger
import java.util.zip.CRC32

/**
 * Applies an instant patch: verifies, then redefines the request's classes in the live server.
 *
 * The safety split with the CLI: the CLI's classifier decides *whether* a change-set is safe to
 * patch; this class verifies the CLI's premise — that the server is actually running the bytes the
 * CLI diffed against. The verification source is the agent's load-hook CRC registry
 * ([AgentAccess.loadedCrc]): the filesystem is already overwritten by verify time, and
 * retransform-capture is byte-unfaithful (HotSpot reconstitutes class files for retransformers), so
 * the bytes recorded at definition time are the only truthful record. Natively loaded plugins never
 * match literally — Paper's compatibility pass (Commodore) re-encodes every legacy-plugin class
 * between jar and defineClass — so a define-record mismatch falls back to comparing the defining
 * loader's raw source bytes against the baseline; patched classes must match their patch record
 * exactly. That fallback holds only where the re-encode is semantically neutral, which is the
 * modern case: for a **legacy** plugin (no `api-version`) Commodore's rewrite also renames NMS
 * types and converts materials, so redefining with the raw build bytes would strip live behavior
 * and the method would die with `NoSuchMethodError` at the next call — those requests arrive with
 * `sourceFallbackAllowed = false` and refuse instead. Known residual: a plugin declaring an
 * `api-version` older than the server's can still receive semantic reroutes, so a body-only patch
 * to a class using a rerouted API is a documented limitation (follow-up: run the new bytes through
 * the server's own `processClass` before redefining, which removes the whole question). Any
 * mismatch refuses the whole request. The JVM's own
 * [UnmodifiableClassException]/[UnsupportedOperationException] veto stays as the final backstop,
 * and `redefineClasses` is all-or-nothing, so a failure never leaves half a patch applied.
 */
class InstantSwapper(
    private val logger: Logger,
    private val instrumentationProvider: () -> Instrumentation? = { AgentAccess.instrumentation() },
    private val loadedCrcProvider: (ClassLoader, String) -> Long = AgentAccess::loadedCrc,
    private val wasPatchedProvider: (ClassLoader, String) -> Boolean = AgentAccess::wasPatched,
    private val crcUpdater: (ClassLoader, String, Long) -> Unit = AgentAccess::updateCrc,
) {
  sealed class Outcome {
    /**
     * Everything applied. [patched] counts redefined + already-current classes; [appliedClasses]
     * names every class now verifiably running the requested bytes, which is what the CLI advances
     * its baseline against.
     */
    data class Applied(
        val patched: Int,
        val appliedClasses: List<String>,
    ) : Outcome()

    /** A precondition or verification check said no; nothing was touched. */
    data class Refused(val reason: String) : Outcome()

    /** The redefine attempt itself errored (JVM veto included); nothing was applied. */
    data class Failed(val reason: String) : Outcome()
  }

  /**
   * [sourceFallbackAllowed] is false for a plugin whose bytecode the server rewrites *semantically*
   * at define time (a legacy plugin, i.e. no `api-version` in plugin.yml), where the source-bytes
   * fallback would vouch for bytes that lose the rewrite. See the class KDoc.
   */
  fun apply(
      request: HostInstantSwapRequest,
      pluginClassLoader: ClassLoader,
      sourceFallbackAllowed: Boolean = true,
  ): Outcome {
    val inst =
        instrumentationProvider() ?: return Outcome.Refused("instrumentation agent not loaded")
    if (!inst.isRedefineClassesSupported) {
      return Outcome.Refused("JVM does not support class redefinition")
    }

    val patches = decode(request.classes) ?: return Outcome.Failed("undecodable class payload")
    val batch = Verification(pluginClassLoader, sourceFallbackAllowed)
    return try {
      for ((entry, newBytes) in patches) batch.verify(entry, newBytes)
      redefine(inst, batch.definitions)
      Outcome.Applied(patched = batch.applied.size, appliedClasses = batch.applied)
    } catch (e: CannotVerifyException) {
      if (batch.landed) Outcome.Failed(e.reason) else Outcome.Refused(e.reason)
    } catch (e: RedefinitionException) {
      Outcome.Failed(e.reason)
    }
  }

  /** Stops the request: one of its classes is not what the CLI diffed against. */
  private class CannotVerifyException(val reason: String, cause: Throwable? = null) :
      Exception(reason, cause)

  /** The JVM turned the batch down, as a whole. */
  private class RedefinitionException(val reason: String, cause: Throwable) :
      Exception(reason, cause)

  /** One request's verification pass: what it vouches for so far. */
  private inner class Verification(
      private val pluginClassLoader: ClassLoader,
      private val sourceFallbackAllowed: Boolean,
  ) {
    /** Classes to redefine. A class already running the requested bytes is not among them. */
    val definitions = mutableListOf<ClassDefinition>()
    val applied = mutableListOf<String>()

    /**
     * Whether a force-load defined a class that wasn't loaded before. Refused promises "nothing was
     * touched", and that promise expires here. Verification is necessarily interleaved with this
     * side effect — the CRC registry holds nothing for a class until it loads, which is exactly why
     * the force-load exists — so once one has landed, a later no is reported as Failed. Both send
     * the CLI down the structural path; only the promise differs.
     */
    var landed = false
      private set

    fun verify(entry: HostInstantClassEntry, newBytes: ByteArray) {
      val cls = forceLoad(entry.fqcn)
      // Verify against the loader that actually DEFINED the class (delegation may have resolved
      // it elsewhere — patching a parent-owned class is never what the CLI vouched for).
      val definingLoader =
          cls.classLoader ?: cannotVerify("class ${entry.fqcn} resolved from the bootstrap loader")
      when (val loadedCrc = loadedCrcProvider(definingLoader, entry.fqcn)) {
        AgentAccess.UNKNOWN_CRC -> cannotVerify("no load record for ${entry.fqcn} — cannot verify")
        // A freshly force-loaded class on a directory-backed loader already read the new bytes.
        crc32(newBytes) -> {}
        entry.expectedCrc32 -> definitions += ClassDefinition(cls, newBytes)
        else -> {
          verifySource(entry, definingLoader, loadedCrc)
          definitions += ClassDefinition(cls, newBytes)
        }
      }
      applied += entry.fqcn
    }

    /**
     * Force-loads a changed-but-unloaded class (no initialization) so a jar-backed loader's stale
     * bytes are in the redefinition batch too — otherwise a later lazy load would resurrect the old
     * bytes from the jar. The load also populates the agent's CRC registry.
     *
     * Whether it defines something new has to be sampled BEFORE it runs (the load hook records the
     * class the moment it lands) and across the whole delegation chain, since the registry is keyed
     * by defining loader and a parent may have held the class all along.
     */
    private fun forceLoad(fqcn: String): Class<*> {
      val wasRecorded = recordedInChain(pluginClassLoader, fqcn)
      val cls =
          try {
            Class.forName(fqcn, false, pluginClassLoader)
          } catch (e: ClassNotFoundException) {
            cannotVerify("class $fqcn is not loadable in the live server", e)
          } catch (e: LinkageError) {
            cannotVerify("class $fqcn failed to link: ${e.message}", e)
          }
      if (!wasRecorded) landed = true
      return cls
    }

    /**
     * The defined bytes don't literally match the CLI's baseline. That is expected for natively
     * loaded plugins: Paper's compatibility pass (Commodore) re-encodes every legacy-plugin class
     * at define time, so the define CRC never equals the build CRC. The loader's own resource bytes
     * are pre-transform — if THEY match the baseline, the running class is verifiably derived from
     * it. Never applies to a patched class: its source no longer describes what's running, so only
     * the patch record may vouch.
     */
    private fun verifySource(
        entry: HostInstantClassEntry,
        definingLoader: ClassLoader,
        loadedCrc: Long,
    ) {
      if (!sourceFallbackAllowed) {
        cannotVerify(
            "the server rewrites ${entry.fqcn}'s bytecode at load (legacy api-version) — " +
                "a patch cannot preserve that rewrite"
        )
      }
      val sourceCrc = sourceCrc(definingLoader, entry.fqcn)
      if (wasPatchedProvider(definingLoader, entry.fqcn) || sourceCrc != entry.expectedCrc32) {
        logger.fine(
            "Instant verify mismatch on ${entry.fqcn}: loaded=$loadedCrc " +
                "expected=${entry.expectedCrc32} source=$sourceCrc"
        )
        cannotVerify(
            "baseline drift on ${entry.fqcn} — the server is not running the bytes " +
                "the CLI diffed against"
        )
      }
    }

    private fun cannotVerify(reason: String, cause: Throwable? = null): Nothing =
        throw CannotVerifyException(reason, cause)
  }

  /** Redefines the whole batch or nothing, then records the new bytes as what is running. */
  private fun redefine(inst: Instrumentation, definitions: List<ClassDefinition>) {
    if (definitions.isEmpty()) return
    try {
      @Suppress("SpreadOperator") // The JVM's own signature; a batch is a handful of classes.
      inst.redefineClasses(*definitions.toTypedArray())
    } catch (e: LinkageError) {
      // redefineClasses documents ClassFormatError, NoClassDefFoundError,
      // UnsupportedClassVersionError and ClassCircularityError, and throws VerifyError in
      // practice — every one an Error, so the Exception catch below never sees them. A verifier
      // rejection is the single most likely redefine failure.
      jvmRejected(e)
    } catch (e: UnsupportedOperationException) {
      jvmRejected(e)
    } catch (e: UnmodifiableClassException) {
      jvmRejected(e)
    } catch (
        @Suppress("TooGenericExceptionCaught") // Any escape here would leave the CLI's await
        // hanging until timeout with no reason; report it as the failed outcome instead.
        e: Exception) {
      throw RedefinitionException("redefinition failed: ${e.javaClass.simpleName}: ${e.message}", e)
    }
    // The load hook records only initial definitions, so this is the one write path for patches.
    for (definition in definitions) {
      val cls = definition.definitionClass
      crcUpdater(cls.classLoader, cls.name, crc32(definition.definitionClassFile))
    }
  }

  private fun jvmRejected(e: Throwable): Nothing =
      throw RedefinitionException(
          "JVM rejected redefinition: ${e.javaClass.simpleName}: ${e.message}",
          e,
      )

  /**
   * Whether any loader [loader] can delegate to already has a load record for [fqcn] — i.e. whether
   * resolving it can answer from a class that was defined before this request. Walks the parent
   * chain because delegation is what decides which loader ends up defining, and only that loader
   * keys the registry.
   *
   * Residual: a loader graph that resolves outside its parent chain (one plugin borrowing another's
   * loader) reads as unrecorded, so a refusal there is reported as the more conservative Failed.
   * Both outcomes send the CLI down the structural path; only the "nothing was touched" promise
   * differs.
   */
  private fun recordedInChain(loader: ClassLoader, fqcn: String): Boolean =
      generateSequence(loader) { it.parent }
          .any { loadedCrcProvider(it, fqcn) != AgentAccess.UNKNOWN_CRC }

  /**
   * CRC32 of the class-file bytes [loader]'s own source (jar or directory) serves for [fqcn], or
   * [AgentAccess.UNKNOWN_CRC] when it has none. Resource reads bypass define-time transforms, and a
   * `URLClassLoader`'s open jar handle keeps serving the entries the loader actually defines from
   * even if the file on disk was since replaced. `findResource` over `getResource` so parent
   * delegation can't answer for a class this loader owns.
   */
  private fun sourceCrc(loader: ClassLoader, fqcn: String): Long {
    val path = classPath(fqcn)
    val url =
        (if (loader is URLClassLoader) loader.findResource(path) else loader.getResource(path))
            ?: return AgentAccess.UNKNOWN_CRC
    return try {
      jarEntryCrc(url) ?: url.openStream().use { crc32(it.readBytes()) }
    } catch (e: java.io.IOException) {
      logger.fine("Instant verify: cannot read source bytes for $fqcn: ${e.message}")
      AgentAccess.UNKNOWN_CRC
    }
  }

  /**
   * The CRC32 a jar's central directory already records for [url]'s entry, or null when [url] isn't
   * a jar entry (a directory-backed loader) or the jar omits it.
   *
   * ZIP stores the CRC32 of the *uncompressed* entry, which is exactly the value the stream read
   * would compute — so on the branch that matters this skips inflating every patched class. That
   * branch is not the exception: for a natively loaded plugin Commodore re-encodes at define time,
   * so the define CRC never matches and every class in the request takes it, on the main thread
   * inside the tick budget. The JDK caches the open `JarFile` behind `jar:` URLs, so the whole
   * request reads one already-parsed central directory.
   *
   * That cached handle is deliberate on both counts. It adds no file lock of its own: it is the
   * same `JarFile` the defining loader already holds open for the process lifetime, so nothing here
   * extends how long the plugin jar stays pinned (which matters on Windows, where an open handle
   * blocks the deploy's replace). More importantly it is load-bearing for correctness — reading
   * through the loader's own handle keeps the verify seeing the bytes that loader actually defines
   * from, even after the file on disk has been replaced by the very build being verified against.
   * Opening a fresh `ZipFile` on the path would read the post-replace bytes and cheerfully
   * "confirm" a baseline the JVM is not running.
   */
  private fun jarEntryCrc(url: URL): Long? {
    if (!url.protocol.equals("jar", ignoreCase = true)) return null
    val connection = url.openConnection() as? JarURLConnection ?: return null
    connection.useCaches = true
    return connection.jarEntry?.crc?.takeIf { it >= 0 }
  }

  /** Decodes base64 payloads; null on any malformed entry. */
  private fun decode(
      entries: List<HostInstantClassEntry>
  ): List<Pair<HostInstantClassEntry, ByteArray>>? =
      try {
        entries.map { it to Base64.getDecoder().decode(it.data) }
      } catch (e: IllegalArgumentException) {
        logger.warning("Instant swap payload not decodable: ${e.message}")
        null
      }

  private fun classPath(fqcn: String): String = fqcn.replace('.', '/') + ".class"

  private fun crc32(bytes: ByteArray): Long = CRC32().apply { update(bytes) }.value
}
