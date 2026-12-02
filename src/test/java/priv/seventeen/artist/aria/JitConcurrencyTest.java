package priv.seventeen.artist.aria;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import priv.seventeen.artist.aria.api.AriaCompiledRoutine;
import priv.seventeen.artist.aria.callable.FunctionCallable;
import priv.seventeen.artist.aria.callable.InvocationData;
import priv.seventeen.artist.aria.context.Context;
import priv.seventeen.artist.aria.context.GlobalStorage;
import priv.seventeen.artist.aria.context.LocalStorage;
import priv.seventeen.artist.aria.context.ScopeStack;
import priv.seventeen.artist.aria.context.VariableKey;
import priv.seventeen.artist.aria.exception.AriaRuntimeException;
import priv.seventeen.artist.aria.object.IAriaObject;
import priv.seventeen.artist.aria.value.FunctionValue;
import priv.seventeen.artist.aria.value.IValue;
import priv.seventeen.artist.aria.value.NumberValue;
import priv.seventeen.artist.aria.value.ObjectValue;
import priv.seventeen.artist.aria.value.Variable;
import priv.seventeen.artist.aria.value.reference.VariableReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated("Temporarily captures generated classes with aria.jit.dump")
class JitConcurrencyTest {
    @Test
    void closureAndRoutineCompileTheSameColdBodyOnce(@TempDir Path dump) throws Exception {
        VariableKey hostName = VariableKey.of("sampleHud");
        AtomicInteger samples = new AtomicInteger();
        var host = new FunctionValue(data -> {
            samples.incrementAndGet();
            return data.get(0);
        });
        Context closureContext = Aria.createContext();
        closureContext.getLocalVariable(hostName).setValue(host);
        var definition = Aria.compile("hud", "var.read = -> { return sampleHud(args[0]) }");
        definition.execute(closureContext);
        var read = (FunctionValue) closureContext.getLocalVariable(VariableKey.of("read")).ariaValue();
        var routine = new AriaCompiledRoutine("read", read.getSourceProgram(), definition.getTracker());

        CountDownLatch firstLookup = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        var storage = new LocalStorage() {
            private final AtomicBoolean first = new AtomicBoolean(true);

            @Override
            public VariableReference getVarVariableExisting(VariableKey key) {
                if (key.equals(hostName) && first.getAndSet(false)) {
                    // Pause the first compiler while it resolves a possible sibling function.
                    firstLookup.countDown();
                    await(resume);
                }
                return super.getVarVariableExisting(key);
            }
        };
        Context routineContext = new Context(closureContext.getGlobalStorage(), storage, new ScopeStack());
        routineContext.getLocalVariable(hostName).setValue(host);
        routineContext.setArgs(new IValue<?>[]{new NumberValue(21)});

        var pool = Executors.newFixedThreadPool(2);
        String previousDump = System.setProperty("aria.jit.dump", dump.toString());
        try {
            var direct = pool.submit(() -> routine.execute(routineContext).numberValue());
            await(firstLookup);
            var nested = pool.submit(() -> read.getCallable().invoke(new InvocationData(
                    closureContext, null, new IValue<?>[]{new NumberValue(42)})).numberValue());
            assertEquals(42.0, nested.get(10, TimeUnit.SECONDS));
            resume.countDown();
            assertEquals(21.0, direct.get(10, TimeUnit.SECONDS));
            assertEquals(2, samples.get());
            assertTrue(routine.getProgram().isCompiled());
            try (var classes = Files.list(dump)) {
                assertEquals(1, classes.filter(path -> path.getFileName().toString().endsWith(".class")).count());
            }
        } finally {
            resume.countDown();
            pool.shutdownNow();
            if (previousDump == null) System.clearProperty("aria.jit.dump");
            else System.setProperty("aria.jit.dump", previousDump);
        }
    }

    @Test
    void deoptimizationDuringCallContextCreationPreservesTheHealthyRead() throws Exception {
        var routine = Aria.compile("readHud", "return args[0].coordinate");
        AtomicInteger reads = new AtomicInteger();
        var healthyArgs = new IValue<?>[]{hudProperty(reads::incrementAndGet)};
        var healthyContext = Aria.createContext();
        healthyContext.setArgs(healthyArgs);
        assertEquals(42.0, routine.execute(healthyContext).numberValue());
        assertTrue(routine.getProgram().isCompiled());

        CountDownLatch creatingContext = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        var captured = new Context(new GlobalStorage()) {
            @Override
            public Context createCallContext(IValue<?> self, IValue<?>[] args) {
                creatingContext.countDown();
                await(resume);
                return super.createCallContext(self, args);
            }
        };
        var closure = new FunctionCallable(routine.getProgram(), captured);
        var failedContext = Aria.createContext();
        AtomicInteger failedReads = new AtomicInteger();
        failedContext.setArgs(new IValue<?>[]{hudProperty(() -> {
            failedReads.incrementAndGet();
            throw new IllegalStateException("HUD was closed");
        })});
        var pool = Executors.newSingleThreadExecutor();
        try {
            var healthyRead = pool.submit(() -> closure.invoke(
                    new InvocationData(healthyContext, null, healthyArgs)).numberValue());
            await(creatingContext);
            AriaRuntimeException failure = assertThrows(AriaRuntimeException.class, () -> routine.execute(failedContext));
            assertTrue(failure.getMessage().contains("HUD was closed"));
            assertFalse(routine.getProgram().isCompiled());
            resume.countDown();
            assertEquals(42.0, healthyRead.get(10, TimeUnit.SECONDS));
            assertEquals(2, reads.get()); // Warm-up and overlapping read.
            assertEquals(1, failedReads.get());
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }

    private static ObjectValue<IAriaObject> hudProperty(Runnable read) {
        return new ObjectValue<>(new IAriaObject() {
            @Override public String getTypeName() { return "Hud"; }

            @Override public Variable getVariable(String name) {
                assertEquals("coordinate", name);
                read.run();
                return new Variable.Normal(new VariableReference(new NumberValue(42)));
            }
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "Timed out waiting for the other call");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
