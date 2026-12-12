package com.kinonit.etl.env;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class EnvTest {

    @Test
    void parsesBasicKeys() {
        Map<String, String> m = Env.parse("PGHOST=localhost\nPGPORT=5432\nPGUSER=kinonit\n");
        assertEquals("localhost", m.get("PGHOST"));
        assertEquals("5432", m.get("PGPORT"));
        assertEquals("kinonit", m.get("PGUSER"));
    }

    @Test
    void skipsCommentsAndBlankLines() {
        Map<String, String> m = Env.parse("""
                # комментарий
                TMDB_API_KEY=abc123

                # ещё комментарий
                PGDATABASE=kinonit
                """);
        assertEquals("abc123", m.get("TMDB_API_KEY"));
        assertEquals("kinonit", m.get("PGDATABASE"));
        assertEquals(2, m.size());
    }

    @Test
    void stripsMatchingQuotes() {
        Map<String, String> m = Env.parse("""
                A="dvoynye"
                B='odnarnye'
                C=без кавычек
                """);
        assertEquals("dvoynye", m.get("A"));
        assertEquals("odnarnye", m.get("B"));
        assertEquals("без кавычек", m.get("C"));
    }

    @Test
    void handlesCrlfAndWhitespace() {
        Map<String, String> m = Env.parse("PGHOST = spacey \r\nPGPORT = 5433\r\n");
        assertEquals("spacey", m.get("PGHOST"));
        assertEquals("5433", m.get("PGPORT"));
    }

    @Test
    void splitsOnFirstEqualsOnly() {
        Map<String, String> m = Env.parse("PGPASSWORD=a=b=c");
        assertEquals("a=b=c", m.get("PGPASSWORD"));
    }

    @Test
    void laterKeyWins() {
        Map<String, String> m = Env.parse("A=1\nA=2");
        assertEquals("2", m.get("A"));
    }

    @Test
    void emptyContentGivesEmptyMap() {
        assertTrue(Env.parse("").isEmpty());
        assertTrue(Env.parse("# только комментарии\n").isEmpty());
    }

    @Test
    void missingValueIsNull() {
        Map<String, String> m = Env.parse("A=1");
        assertNull(m.get("B"));
    }
}
