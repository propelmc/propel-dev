package dev.propelmc.agent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.net.URLClassLoader;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

class PropelDevAgentTest {

    private final List<ClassFileTransformer> registered = new ArrayList<>();

    private Instrumentation mockInstrumentation() {
        return (Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
                Instrumentation.class.getClassLoader(),
                new Class[]{Instrumentation.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("addTransformer") && args != null && args.length >= 1) {
                        registered.add((ClassFileTransformer) args[0]);
                    }
                    if (method.getName().equals("toString")) return "mock-instrumentation";
                    return null;
                }
        );
    }

    @BeforeEach
    void resetInstrumentation() throws Exception {
        Field field = PropelDevAgent.class.getDeclaredField("instrumentation");
        field.setAccessible(true);
        field.set(null, null);
        registered.clear();
    }

    @Test
    void getInstrumentationReturnsNullBeforePremain() {
        assertNull(PropelDevAgent.getInstrumentation(),
                "Should return null before premain is called");
    }

    @Test
    void premainStoresInstrumentationAndRegistersTheCrcRecorder() {
        Instrumentation inst = mockInstrumentation();

        PropelDevAgent.premain(null, inst);

        assertSame(inst, PropelDevAgent.getInstrumentation(),
                "Should return the same instance that was passed to premain");
        assertEquals(1, registered.size(),
                "premain must register the CRC-recording load hook");
    }

    @Test
    void multiplePremainCallsLastOneWins() {
        Instrumentation first = mockInstrumentation();
        Instrumentation second = mockInstrumentation();

        PropelDevAgent.premain(null, first);
        PropelDevAgent.premain(null, second);

        assertSame(second, PropelDevAgent.getInstrumentation(),
                "Last premain call should win");
    }

    // ── CRC registry ────────────────────────────────────────────────────

    @Test
    void loadHookRecordsTheCrcOfInitiallyDefinedBytes() throws Exception {
        PropelDevAgent.premain(null, mockInstrumentation());
        ClassFileTransformer recorder = registered.get(0);
        ClassLoader loader = new URLClassLoader(new URL[0], null);
        byte[] bytes = {1, 2, 3, 4};

        byte[] result = recorder.transform(
                (Module) null, loader, "com/example/Foo", null, null, bytes);

        assertNull(result, "the recorder must never transform");
        CRC32 crc = new CRC32();
        crc.update(bytes);
        assertEquals(crc.getValue(), PropelDevAgent.getLoadedCrc(loader, "com.example.Foo"));
    }

    @Test
    void redefinitionPassesAreNotRecordedByTheHook() throws Exception {
        // The patcher records successful redefinitions explicitly via updateCrc; the hook must
        // ignore non-initial passes so a foreign retransform's reconstituted bytes can't corrupt
        // the registry.
        PropelDevAgent.premain(null, mockInstrumentation());
        ClassFileTransformer recorder = registered.get(0);
        ClassLoader loader = new URLClassLoader(new URL[0], null);

        recorder.transform((Module) null, loader, "com/example/Foo", String.class, null,
                new byte[]{9, 9, 9});

        assertEquals(PropelDevAgent.UNKNOWN_CRC,
                PropelDevAgent.getLoadedCrc(loader, "com.example.Foo"));
    }

    @Test
    void updateCrcOverridesTheLoadRecord() {
        ClassLoader loader = new URLClassLoader(new URL[0], null);

        PropelDevAgent.updateCrc(loader, "com.example.Foo", 42L);
        assertEquals(42L, PropelDevAgent.getLoadedCrc(loader, "com.example.Foo"));

        PropelDevAgent.updateCrc(loader, "com.example.Foo", 43L);
        assertEquals(43L, PropelDevAgent.getLoadedCrc(loader, "com.example.Foo"));
    }

    @Test
    void unknownClassesAndNullLoadersReportUnknownCrc() {
        ClassLoader loader = new URLClassLoader(new URL[0], null);

        assertEquals(PropelDevAgent.UNKNOWN_CRC,
                PropelDevAgent.getLoadedCrc(loader, "com.example.NeverSeen"));
        assertEquals(PropelDevAgent.UNKNOWN_CRC,
                PropelDevAgent.getLoadedCrc(null, "com.example.Foo"));
        // A null loader update must be ignored, not throw.
        PropelDevAgent.updateCrc(null, "com.example.Foo", 1L);
    }

    @Test
    void patchRecordsWinOverDefineRecordsAndFlagWasPatched() throws Exception {
        PropelDevAgent.premain(null, mockInstrumentation());
        ClassFileTransformer recorder = registered.get(0);
        ClassLoader loader = new URLClassLoader(new URL[0], null);
        byte[] defined = {1, 2, 3, 4};

        recorder.transform((Module) null, loader, "com/example/Foo", null, null, defined);
        assertFalse(PropelDevAgent.wasPatched(loader, "com.example.Foo"),
                "a plain define is not a patch");

        PropelDevAgent.updateCrc(loader, "com.example.Foo", 42L);

        assertEquals(42L, PropelDevAgent.getLoadedCrc(loader, "com.example.Foo"),
                "the patch record describes what's running now");
        assertTrue(PropelDevAgent.wasPatched(loader, "com.example.Foo"));
        assertFalse(PropelDevAgent.wasPatched(loader, "com.example.Other"));
        assertFalse(PropelDevAgent.wasPatched(null, "com.example.Foo"));
    }

    // ── Package filter ──────────────────────────────────────────────────

    @Test
    void parsePrefixesConvertsPackagesToInternalFormPrefixes() {
        assertArrayEquals(new String[]{"com/acme/", "dev/propelmc/"},
                PropelDevAgent.parsePrefixes("com.acme, dev.propelmc"));
        assertArrayEquals(new String[]{"com/acme/"},
                PropelDevAgent.parsePrefixes("com.acme,, ,"));
    }

    @Test
    void parsePrefixesOnNullOrBlankArgsRecordsEverything() {
        assertArrayEquals(new String[0], PropelDevAgent.parsePrefixes(null));
        assertArrayEquals(new String[0], PropelDevAgent.parsePrefixes("  "));
        assertTrue(PropelDevAgent.records(new String[0], "any/thing/At/All"),
                "no prefixes means record everything — the bare -javaagent contract");
    }

    @Test
    void recordsMatchesOnlyClassesUnderAPrefix() {
        String[] prefixes = PropelDevAgent.parsePrefixes("com.acme");
        assertTrue(PropelDevAgent.records(prefixes, "com/acme/Foo"));
        assertTrue(PropelDevAgent.records(prefixes, "com/acme/util/Helper"));
        assertFalse(PropelDevAgent.records(prefixes, "com/acmeplugin/Foo"),
                "the trailing slash must prevent sibling-package prefix bleed");
        assertFalse(PropelDevAgent.records(prefixes, "net/minecraft/server/Level"));
    }

    @Test
    void loadHookSkipsClassesOutsideTheConfiguredPackages() throws Exception {
        PropelDevAgent.premain("com.example", mockInstrumentation());
        ClassFileTransformer recorder = registered.get(0);
        ClassLoader loader = new URLClassLoader(new URL[0], null);
        byte[] bytes = {1, 2, 3, 4};

        recorder.transform((Module) null, loader, "net/minecraft/server/Level", null, null, bytes);
        recorder.transform((Module) null, loader, "com/example/Foo", null, null, bytes);

        assertEquals(PropelDevAgent.UNKNOWN_CRC,
                PropelDevAgent.getLoadedCrc(loader, "net.minecraft.server.Level"),
                "an out-of-package class must never be hashed or retained");
        CRC32 crc = new CRC32();
        crc.update(bytes);
        assertEquals(crc.getValue(), PropelDevAgent.getLoadedCrc(loader, "com.example.Foo"));
    }

    @Test
    void registryIsScopedPerLoader() {
        ClassLoader a = new URLClassLoader(new URL[0], null);
        ClassLoader b = new URLClassLoader(new URL[0], null);

        PropelDevAgent.updateCrc(a, "com.example.Foo", 1L);
        PropelDevAgent.updateCrc(b, "com.example.Foo", 2L);

        assertEquals(1L, PropelDevAgent.getLoadedCrc(a, "com.example.Foo"));
        assertEquals(2L, PropelDevAgent.getLoadedCrc(b, "com.example.Foo"));
    }

    // ── Packages named at runtime ───────────────────────────────────────

    private static long recordedAs(ClassFileTransformer recorder, ClassLoader loader, String name)
            throws Exception {
        recorder.transform((Module) null, loader, name, null, null, new byte[] {1, 2, 3});
        return PropelDevAgent.getLoadedCrc(loader, name.replace('/', '.'));
    }

    @Test
    void theSentinelRecordsNothingUntilThePackagesAreKnown() throws Exception {
        PropelDevAgent.premain(PropelDevAgent.RECORD_LATER, mockInstrumentation());
        ClassFileTransformer recorder = registered.get(0);
        ClassLoader loader = new URLClassLoader(new URL[0], null);

        assertEquals(PropelDevAgent.UNKNOWN_CRC, recordedAs(recorder, loader, "me/dev/Early"));

        PropelDevAgent.setRecordedPackages("me.dev,org.other");
        assertNotEquals(PropelDevAgent.UNKNOWN_CRC, recordedAs(recorder, loader, "me/dev/Late"));
        assertNotEquals(PropelDevAgent.UNKNOWN_CRC, recordedAs(recorder, loader, "org/other/Too"));
        assertEquals(PropelDevAgent.UNKNOWN_CRC, recordedAs(recorder, loader, "net/paper/Server"));
        assertEquals(
                PropelDevAgent.UNKNOWN_CRC,
                PropelDevAgent.getLoadedCrc(loader, "me.dev.Early"),
                "what was defined before stays unknown");
    }

    @Test
    void packagesNamedAtRuntimeTakeThePlaceOfTheArguments() throws Exception {
        PropelDevAgent.premain("me.old", mockInstrumentation());
        ClassFileTransformer recorder = registered.get(0);
        ClassLoader loader = new URLClassLoader(new URL[0], null);

        PropelDevAgent.setRecordedPackages("me.dev");
        assertEquals(PropelDevAgent.UNKNOWN_CRC, recordedAs(recorder, loader, "me/old/Plugin"));
        assertNotEquals(PropelDevAgent.UNKNOWN_CRC, recordedAs(recorder, loader, "me/dev/Plugin"));

        PropelDevAgent.setRecordedPackages("");
        assertNotEquals(PropelDevAgent.UNKNOWN_CRC, recordedAs(recorder, loader, "Unpackaged"));
    }
}
