package com.singlestore.intellij.query

import org.junit.Assert.*
import org.junit.Test

class SqlStatementsTest {
    @Test
    fun parsesSelectionsAndCursorWithDelimiterChangesAndQuotedText() {
        val text = """
            SELECT ';', `a;b`, 'it\'s;ok'; -- ;
            DELIMITER //
            CREATE PROCEDURE p() BEGIN
              SELECT 'x//y'; # //
              SELECT 2; /* // */
            END//
            DELIMITER ;
            SELECT 3;
        """.trimIndent()
        val selected = statementsInSelection(text, 0, text.length)
        assertEquals(3, selected.size)
        assertTrue(selected[1].sql.startsWith("CREATE PROCEDURE"))
        assertTrue(selected[1].sql.contains("SELECT 2;"))
        assertEquals(selected[1].sql, statementAtCursor(text, text.indexOf("SELECT 2"))?.sql)
        assertEquals("SELECT 3", statementAtCursor(text, text.lastIndexOf("SELECT 3"))?.sql)
        val from = text.indexOf("CREATE PROCEDURE")
        val to = text.indexOf("\nDELIMITER ;")
        assertEquals(listOf(selected[1].sql), statementsInSelection(text, from, to).map { it.sql })
        assertNull(statementAtCursor(text, text.indexOf("DELIMITER //") + 2))
    }

    @Test
    fun rejectsInvalidSqlAndNeverRunsCommentOnlyOrInterstatementWhitespace() {
        assertTrue(statementsInSelection("-- comment;\n/* ; */; # only", 0, 27).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { statementsInSelection("SELECT 'oops;", 0, 13) }
        assertThrows(IllegalArgumentException::class.java) { statementAtCursor("SELECT 1 /* oops", 2) }
        assertThrows(IllegalArgumentException::class.java) { statementsInSelection("DELIMITER\nSELECT 1;", 0, 19) }
        val text = "SELECT 1;   SELECT 'unfinished"
        assertEquals("SELECT 1", statementAtCursor(text, 2)?.sql)
        assertNull(statementAtCursor(text, 10))
        assertThrows(IllegalArgumentException::class.java) { statementAtCursor(text, 17) }
        assertEquals(listOf("SELECT 1", "SELECT 2"), statementsInSelection("SELECT 1; SELECT 2", 0, 18).map { it.sql })
    }
}
