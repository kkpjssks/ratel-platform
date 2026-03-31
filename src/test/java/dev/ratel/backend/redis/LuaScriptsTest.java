package dev.ratel.backend.redis;

import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

class LuaScriptsTest {

    // ── load(): missing classpath resource → IllegalStateException ────────────

    @Test
    void load_missingResource_throwsIllegalState() throws Exception {
        Method m = LuaScripts.class.getDeclaredMethod("load", String.class);
        m.setAccessible(true);

        InvocationTargetException ex = assertThrows(InvocationTargetException.class,
                () -> m.invoke(null, "nonexistent/missing.lua"));

        assertInstanceOf(IllegalStateException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("not found on classpath"),
                "message must name the missing path");
    }
}
