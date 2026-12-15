/*
 * Copyright (c) 2026, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.postgresql.PGProperty;
import org.postgresql.jdbc.PreferQueryMode;
import org.postgresql.test.TestUtil;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;
import java.util.Random;

/**
 * A failure while a statement is being sent must not leave part of a message on the connection.
 * Otherwise the server reads the bytes of the next message as the rest of the interrupted one,
 * and a crafted parameter value can be parsed as a Query message of its own.
 */
@ParameterizedClass
@MethodSource("data")
public class StreamParameterSendFailureTest extends BaseTest4 {
  private final String table;
  private final String injectedTable;

  public StreamParameterSendFailureTest(PreferQueryMode preferQueryMode) {
    setPreferQueryMode(preferQueryMode);
    String suffix = preferQueryMode.name().toLowerCase(Locale.ROOT);
    this.table = "stream_send_failure_" + suffix;
    this.injectedTable = "stream_send_failure_injected_" + suffix;
  }

  public static Iterable<Object[]> data() {
    return Arrays.asList(new Object[][]{
        {PreferQueryMode.EXTENDED},
        {PreferQueryMode.SIMPLE},
    });
  }

  @Override
  protected void updateProperties(Properties props) {
    super.updateProperties(props);
    // A connection left with a partial message would wait for the rest of it
    PGProperty.SOCKET_TIMEOUT.set(props, 60);
  }

  @Override
  protected void setUp() throws Exception {
    super.setUp();
    TestUtil.createTable(con, table, "id int, img bytea");
    TestUtil.dropTable(con, injectedTable);
  }

  @Override
  protected void tearDown() throws SQLException {
    try (Connection other = TestUtil.openDB()) {
      TestUtil.dropTable(other, table);
      TestUtil.dropTable(other, injectedTable);
    } finally {
      super.tearDown();
    }
  }

  @Test
  void uncheckedExceptionFromStreamDoesNotLeavePartialMessage() throws SQLException {
    byte[] crafted = queryMessage("CREATE TABLE " + injectedTable + " (id int)");
    try (PreparedStatement ps = con.prepareStatement(insertSql())) {
      ps.setInt(1, 1);
      ps.setBinaryStream(2, new FailingInputStream(crafted), 1000);
      Throwable t = assertThrows(Throwable.class, ps::executeUpdate);
      assertCausedBy(t, StreamFailure.class);
    }

    if (preferQueryMode == PreferQueryMode.SIMPLE) {
      // Simple mode renders the query before writing it, so nothing was sent
      assertFalse(con.isClosed(), "the connection should stay usable when nothing was sent");
      assertEquals(42, selectInt("SELECT 42"));
    } else {
      assertTrue(con.isClosed(),
          "the Bind message was interrupted after part of the value was buffered,"
              + " so the connection must be closed");
      // The next statement would complete the interrupted Bind, and its crafted value
      // would be read as a message of its own
      PSQLException e = assertThrows(PSQLException.class, () -> {
        try (PreparedStatement next = con.prepareStatement(insertSql())) {
          next.setInt(1, 2);
          next.setBytes(2, crafted);
          next.executeUpdate();
        }
      });
      assertEquals(PSQLState.CONNECTION_DOES_NOT_EXIST.getState(), e.getSQLState());
    }

    assertEquals(0, countRows(), "no row should be inserted");
    assertFalse(injectedTableExists(), "the crafted Query message must not be executed");
  }

  @Test
  void uncheckedExceptionFromStreamInBatchClosesConnection() throws SQLException {
    byte[] crafted = queryMessage("CREATE TABLE " + injectedTable + " (id int)");
    try (PreparedStatement ps = con.prepareStatement(insertSql())) {
      ps.setInt(1, 1);
      ps.setBytes(2, new byte[]{1, 2, 3});
      ps.addBatch();
      ps.setInt(1, 2);
      ps.setBinaryStream(2, new FailingInputStream(crafted), 1000);
      ps.addBatch();
      assertThrows(Throwable.class, ps::executeBatch);
    }

    // The batch had already written messages whose replies are never read
    assertTrue(con.isClosed(), "the connection must be closed after an interrupted batch");
    assertThrows(PSQLException.class, () -> selectInt("SELECT 42"));

    assertFalse(injectedTableExists(), "the crafted Query message must not be executed");
    try (Connection other = TestUtil.openDB();
         PreparedStatement ps = other.prepareStatement(
             "SELECT count(*) FROM " + table + " WHERE id = 2")) {
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        assertEquals(0, rs.getLong(1), "the failed value must not be inserted");
      }
    }
  }

  @Test
  void reExecutingSpooledStreamReportsBindFailure() throws SQLException {
    // Larger than the in-memory limit, so the value is spooled to a temporary file,
    // which is released after it is sent
    byte[] data = new byte[100 * 1024];
    new Random(31459).nextBytes(data);
    try (PreparedStatement ps = con.prepareStatement(insertSql())) {
      ps.setInt(1, 1);
      ps.setBinaryStream(2, new ByteArrayInputStream(data));
      assertEquals(1, ps.executeUpdate());

      SQLException e = assertThrows(SQLException.class, ps::executeUpdate,
          "re-executing a released stream value should fail as a bind failure");
      assertEquals(PSQLState.INVALID_PARAMETER_VALUE.getState(), e.getSQLState());
    }

    assertFalse(con.isClosed(), "a bind failure should leave the connection usable");
    assertEquals(42, selectInt("SELECT 42"));
    assertEquals(1, countRows(), "the failed execution must not insert a row");
    try (Statement st = con.createStatement();
         ResultSet rs = st.executeQuery("SELECT img FROM " + table)) {
      assertTrue(rs.next());
      assertArrayEquals(data, rs.getBytes(1));
    }
  }

  private String insertSql() {
    return "INSERT INTO " + table + " (id, img) VALUES (?, ?)";
  }

  private int selectInt(String sql) throws SQLException {
    try (Statement st = con.createStatement();
         ResultSet rs = st.executeQuery(sql)) {
      assertTrue(rs.next());
      return rs.getInt(1);
    }
  }

  private long countRows() throws SQLException {
    try (Connection other = TestUtil.openDB();
         Statement st = other.createStatement();
         ResultSet rs = st.executeQuery("SELECT count(*) FROM " + table)) {
      assertTrue(rs.next());
      return rs.getLong(1);
    }
  }

  private boolean injectedTableExists() throws SQLException {
    try (Connection other = TestUtil.openDB();
         PreparedStatement ps = other.prepareStatement(
             "SELECT count(*) FROM pg_catalog.pg_class WHERE relname = ?")) {
      ps.setString(1, injectedTable);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        return rs.getLong(1) != 0;
      }
    }
  }

  /**
   * Builds a Query message, as an attacker would place it in a value.
   */
  private static byte[] queryMessage(String sql) {
    byte[] text = (sql + '\0').getBytes(StandardCharsets.UTF_8);
    ByteBuffer buf = ByteBuffer.allocate(1 + 4 + text.length);
    buf.put((byte) 'Q').putInt(4 + text.length).put(text);
    return buf.array();
  }

  private static void assertCausedBy(Throwable t, Class<? extends Throwable> expected) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (expected.isInstance(c)) {
        return;
      }
    }
    fail("Expected " + expected.getName() + " in the cause chain of " + t, t);
  }

  private static final class StreamFailure extends RuntimeException {
    StreamFailure() {
      super("The application stream failed while the value was being sent");
    }
  }

  /**
   * Returns the given bytes, then fails with an unchecked exception.
   */
  private static final class FailingInputStream extends InputStream {
    private final byte[] prefix;
    private int pos;

    FailingInputStream(byte[] prefix) {
      this.prefix = prefix;
    }

    @Override
    public int read() {
      if (pos >= prefix.length) {
        throw new StreamFailure();
      }
      return prefix[pos++] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (pos >= prefix.length) {
        throw new StreamFailure();
      }
      int n = Math.min(len, prefix.length - pos);
      System.arraycopy(prefix, pos, b, off, n);
      pos += n;
      return n;
    }
  }
}
