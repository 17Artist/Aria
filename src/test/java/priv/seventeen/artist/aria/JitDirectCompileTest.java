package priv.seventeen.artist.aria;

import org.junit.jupiter.api.Test;
import priv.seventeen.artist.aria.callable.FunctionCallable;
import priv.seventeen.artist.aria.callable.InvocationData;
import priv.seventeen.artist.aria.context.Context;
import priv.seventeen.artist.aria.context.GlobalStorage;
import priv.seventeen.artist.aria.context.LocalStorage;
import priv.seventeen.artist.aria.context.ScopeStack;
import priv.seventeen.artist.aria.context.VariableKey;
import priv.seventeen.artist.aria.jit.JITCompiler;
import priv.seventeen.artist.aria.value.FunctionValue;
import priv.seventeen.artist.aria.value.IValue;
import priv.seventeen.artist.aria.value.NumberValue;
import priv.seventeen.artist.aria.value.reference.VariableReference;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JitDirectCompileTest {
    private static final VariableKey FIRST = VariableKey.of("first");
    private static final VariableKey SECOND = VariableKey.of("second");
    private static final String PAIR = """
            var.first = -> { if (args[0] <= 0) { return 1 } return second(args[0] - 1) }
            var.second = -> { if (args[0] <= 0) { return 2 } return first(args[0] - 1) }
            return 0
            """;

    @Test
    void directCompilePreservesTheCallContextOfAnInstalledGroup() throws Exception {
        Context captured = Aria.createContext();
        Aria.compile("pair", PAIR).execute(captured);
        var first = (FunctionValue) captured.getLocalVariable(FIRST).ariaValue();
        var second = (FunctionValue) captured.getLocalVariable(SECOND).ariaValue();
        var body = first.getSourceProgram();
        var compiler = new JITCompiler();
        assertNotNull(compiler.compile(body, captured));
        assertTrue(body.isJitContextFree());
        assertNotNull(second.getSourceProgram().getCompiledCode());

        // A caller may ask for another compiled callable without installing its return value.
        assertNotNull(compiler.compile(body, captured));
        Context caller = Aria.createContext();
        caller.getLocalVariable(FIRST).setValue(first);
        caller.getLocalVariable(SECOND).setValue(new FunctionValue(data -> new NumberValue(77)));
        var invocation = new InvocationData(caller, null, new IValue<?>[]{new NumberValue(1)});
        assertEquals(77.0, new FunctionCallable(body, captured).invoke(invocation).numberValue());
    }

    @Test
    void simultaneousFirstCallsPublishOneRecursiveGroup() throws Exception {
        Thread setupThread = Thread.currentThread();
        var bothDiscovering = new CountDownLatch(2);
        var storage = new LocalStorage() {
            @Override public VariableReference getVarVariableExisting(VariableKey key) {
                if (Thread.currentThread() != setupThread && bothDiscovering.getCount() > 0
                        && (FIRST.equals(key) || SECOND.equals(key))) {
                    bothDiscovering.countDown();
                    try {
                        assertTrue(bothDiscovering.await(10, TimeUnit.SECONDS), "Both cold functions must reach sibling lookup");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                return super.getVarVariableExisting(key);
            }
        };
        Context context = new Context(new GlobalStorage(), storage, new ScopeStack());
        Aria.compile("pair", PAIR).execute(context);
        var first = (FunctionValue) context.getLocalVariable(FIRST).ariaValue();
        var second = (FunctionValue) context.getLocalVariable(SECOND).ariaValue();
        var invocation = new InvocationData(context, null, new IValue<?>[]{new NumberValue(1)});
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> first.getCallable().invoke(invocation).numberValue());
            var b = pool.submit(() -> second.getCallable().invoke(invocation).numberValue());
            assertEquals(2.0, a.get(15, TimeUnit.SECONDS).doubleValue());
            assertEquals(1.0, b.get(15, TimeUnit.SECONDS).doubleValue());
            assertEquals(0L, bothDiscovering.getCount());
            var entry = first.getSourceProgram().getCompiledCode();
            var sibling = second.getSourceProgram().getCompiledCode();
            assertNotNull(entry);
            assertNotNull(sibling);
            assertSame(entry.getClass(), sibling.getClass());
        } finally {
            pool.shutdownNow();
        }
    }
}
