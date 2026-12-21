package today.bonfire.oss.bth4j.sqlite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import today.bonfire.oss.bth4j.exceptions.TaskConfigurationException;
import today.bonfire.oss.bth4j.exceptions.TaskStoreException;
import today.bonfire.oss.bth4j.spi.ClaimRequest;
import today.bonfire.oss.bth4j.spi.LeaseRef;
import today.bonfire.oss.bth4j.spi.QueueGrant;

class SqliteTaskStoreTest {

    private static final DataSource DATA_SOURCE = mock(DataSource.class);

    @Test
    void nullDataSourceAndNullClockAreRejected() {
        assertThatThrownBy(() -> SqliteTaskStore.builder()
                        .dataSource(null)
                        .namespace("bth")
                        .build())
                .isInstanceOf(TaskConfigurationException.class);
        assertThatThrownBy(() -> SqliteTaskStore.builder()
                        .dataSource(DATA_SOURCE)
                        .namespace("bth")
                        .clock(null)
                        .build())
                .isInstanceOf(TaskConfigurationException.class);
    }

    @Test
    void dataSourceAndNamespaceAreRequiredAndTheClockIsNot() {
        assertThatThrownBy(() -> SqliteTaskStore.builder().namespace("bth").build())
                .isInstanceOf(TaskConfigurationException.class)
                .hasMessage("DataSource is required");
        assertThatThrownBy(
                        () -> SqliteTaskStore.builder().dataSource(DATA_SOURCE).build())
                .isInstanceOf(TaskConfigurationException.class)
                .hasMessageStartingWith("namespace must match ");
        assertThatThrownBy(() -> SqliteTaskStore.builder()
                        .dataSource(DATA_SOURCE)
                        .namespace("bth")
                        .clock(null)
                        .build())
                .isInstanceOf(TaskConfigurationException.class)
                .hasMessage("clock is required");
        assertThatCode(() -> SqliteTaskStore.builder()
                        .dataSource(DATA_SOURCE)
                        .namespace("bth")
                        .build())
                .doesNotThrowAnyException();
    }

    @Test
    void oneBuilderBuildsTwoStoresThatDoNotShareItsLaterValues() {
        var builder = SqliteTaskStore.builder().dataSource(DATA_SOURCE).namespace("first");
        var first = builder.build();
        var second = builder.namespace("second").build();

        assertThat(first.schemaStatements().getFirst()).startsWith("CREATE TABLE IF NOT EXISTS first_meta (");
        assertThat(second.schemaStatements().getFirst()).startsWith("CREATE TABLE IF NOT EXISTS second_meta (");
    }

    @Test
    void namespaceMustBeAPlainLowerCaseIdentifier() {
        for (var bad : new String[] {null, "", "Bth", "1bth", "bth-tasks", "bth tasks", "a".repeat(42)}) {
            assertThatThrownBy(() -> SqliteTaskStore.builder()
                            .dataSource(DATA_SOURCE)
                            .namespace(bad)
                            .build())
                    .as("namespace %s", bad)
                    .isInstanceOf(TaskConfigurationException.class)
                    .hasMessageStartingWith("namespace must match ");
        }
        assertThatCode(() -> SqliteTaskStore.builder()
                        .dataSource(DATA_SOURCE)
                        .namespace("bth_2")
                        .build())
                .doesNotThrowAnyException();
        assertThatCode(() -> SqliteTaskStore.builder()
                        .dataSource(DATA_SOURCE)
                        .namespace("a".repeat(41))
                        .clock(Clock.systemUTC())
                        .build())
                .doesNotThrowAnyException();
    }

    @Test
    void namespacesThatWouldMakeTableNamesSqliteReservesAreRejected() {
        for (var reserved : new String[] {"sqlite", "sqlite_", "sqlite_app"}) {
            assertThatThrownBy(() -> SqliteTaskStore.builder()
                            .dataSource(DATA_SOURCE)
                            .namespace(reserved)
                            .build())
                    .as("namespace %s", reserved)
                    .isInstanceOf(TaskConfigurationException.class)
                    .hasMessageStartingWith("namespace " + reserved + " would make table names")
                    .hasMessageContaining("reserves");
        }
        assertThatCode(() -> SqliteTaskStore.builder()
                        .dataSource(DATA_SOURCE)
                        .namespace("sqlitex")
                        .build())
                .doesNotThrowAnyException();
        assertThatCode(() -> SqliteTaskStore.builder()
                        .dataSource(DATA_SOURCE)
                        .namespace("my_sqlite")
                        .build())
                .doesNotThrowAnyException();
    }

    @Test
    void infoNamesTheEngineAndTheSchemaVersion() {
        var info = SqliteTaskStore.builder()
                .dataSource(DATA_SOURCE)
                .namespace("app")
                .build()
                .info();

        assertThat(info.engine()).isEqualTo("sqlite");
        assertThat(info.schemaVersion())
                .isEqualTo(SqliteTaskStore.SCHEMA_VERSION)
                .isEqualTo(2);
    }

    @Test
    void schemaStatementsUseThePrefixAndTheHouseRules() {
        var statements = SqliteTaskStore.builder()
                .dataSource(DATA_SOURCE)
                .namespace("app")
                .build()
                .schemaStatements();

        assertThat(statements).hasSize(17);
        assertThat(statements.getFirst()).startsWith("CREATE TABLE IF NOT EXISTS app_meta (");
        assertThat(statements).allSatisfy(s -> assertThat(s).contains("app_"));
        assertThat(statements)
                .noneSatisfy(s ->
                        assertThat(s).matches("(?is).*\\b(REFERENCES|CHECK|DEFAULT|TRIGGER|ALTER|AUTOINCREMENT)\\b.*"));
        assertThat(statements)
                .filteredOn(s -> s.startsWith("CREATE TABLE"))
                .hasSize(6)
                .allSatisfy(s -> assertThat(s).endsWith(") STRICT"));
        assertThat(statements)
                .contains(
                        "CREATE TABLE IF NOT EXISTS app_type (id INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE) STRICT",
                        "CREATE INDEX IF NOT EXISTS app_task_queued ON app_task (queue_id, due, id, type_id) WHERE state = 0",
                        "CREATE UNIQUE INDEX IF NOT EXISTS app_task_unique_key ON app_task (unique_key)"
                                + " WHERE unique_key IS NOT NULL");
        assertThat(statements)
                .filteredOn(s -> s.startsWith("CREATE TABLE IF NOT EXISTS app_worker"))
                .singleElement()
                .asString()
                .contains("accepting INTEGER NOT NULL", "queue_ids TEXT NOT NULL", "type_ids TEXT NOT NULL");
        assertThat(statements)
                .filteredOn(s -> s.startsWith("CREATE TABLE IF NOT EXISTS app_task"))
                .singleElement()
                .asString()
                .contains("created INTEGER NOT NULL", "due INTEGER NOT NULL", "headers TEXT", "failures TEXT");
        assertThat(statements.getLast()).startsWith("INSERT INTO app_meta").contains("'schema_version', 2");
    }

    @Test
    void emptyClaimsDoNotOpenAConnection() {
        var dataSource = mock(DataSource.class);
        var store = SqliteTaskStore.builder()
                .dataSource(dataSource)
                .namespace("app")
                .build();
        var grants = List.of(new QueueGrant(1, 1, 2));

        assertThat(store.claim(new ClaimRequest(grants, 0, Duration.ofSeconds(30), 1, null)))
                .isEmpty();
        assertThat(store.claim(new ClaimRequest(grants, 1, Duration.ofSeconds(30), 1, Set.of())))
                .isEmpty();
        verifyNoInteractions(dataSource);
    }

    /** A connection whose statements are recorded in {@code statement} and whose prepared statements fail. */
    private static Connection connectionFailingWith(Statement statement, Throwable failure, boolean autoCommit)
            throws SQLException {
        var connection = mock(Connection.class);
        when(connection.getAutoCommit()).thenReturn(autoCommit);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenThrow(failure);
        return connection;
    }

    private static SqliteTaskStore storeOn(Connection connection) throws SQLException {
        var dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        return SqliteTaskStore.builder().dataSource(dataSource).namespace("app").build();
    }

    @Test
    void anErrorInsideAWriteRollsBackTheTransactionItStarted() throws SQLException {
        var error = new AssertionError("injected");
        var statement = mock(Statement.class);
        var connection = connectionFailingWith(statement, error, true);

        assertThatThrownBy(() -> storeOn(connection).ack(1, 1, false, false, null))
                .isSameAs(error);

        var order = inOrder(statement);
        order.verify(statement).execute("BEGIN IMMEDIATE");
        order.verify(statement).execute("ROLLBACK");
        verify(statement, never()).execute("COMMIT");
        verify(connection, never()).setAutoCommit(anyBoolean());
    }

    @Test
    void aConnectionWithoutAutoCommitIsSwitchedOnForTheWriteAndOffAgainAfterARollback() throws SQLException {
        var error = new AssertionError("injected");
        var statement = mock(Statement.class);
        var connection = connectionFailingWith(statement, error, false);

        assertThatThrownBy(() -> storeOn(connection).ack(1, 1, false, false, null))
                .isSameAs(error);

        var order = inOrder(connection, statement);
        order.verify(connection).setAutoCommit(true);
        order.verify(statement).execute("BEGIN IMMEDIATE");
        order.verify(statement).execute("ROLLBACK");
        order.verify(connection).setAutoCommit(false);
        verify(statement, never()).execute("COMMIT");
    }

    @Test
    void aFailedRollbackKeepsTheFailureAndAddsItsOwn() throws SQLException {
        var error = new AssertionError("injected");
        var rollback = new SQLException("connection lost");
        var statement = mock(Statement.class);
        doThrow(rollback).when(statement).execute("ROLLBACK");
        var connection = connectionFailingWith(statement, error, true);

        assertThatThrownBy(() -> storeOn(connection).ack(1, 1, false, false, null))
                .isSameAs(error)
                .hasSuppressedException(rollback);
    }

    @Test
    void aWriteCommitsOnceAndGivesTheConnectionBackWithAutoCommitOff() throws SQLException {
        var statement = mock(Statement.class);
        var prepared = mock(PreparedStatement.class);
        when(prepared.executeUpdate()).thenReturn(1);
        var connection = mock(Connection.class);
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenReturn(prepared);

        assertThat(storeOn(connection).ack(1, 1, false, false, null)).isTrue();

        var order = inOrder(connection, statement);
        order.verify(connection).setAutoCommit(true);
        order.verify(statement).execute("BEGIN IMMEDIATE");
        order.verify(statement).execute("COMMIT");
        order.verify(connection).setAutoCommit(false);
        verify(statement, never()).execute("ROLLBACK");
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void aFailedCommitRollsBack() throws SQLException {
        var busy = new SQLException("database is locked");
        var statement = mock(Statement.class);
        doThrow(busy).when(statement).execute("COMMIT");
        var prepared = mock(PreparedStatement.class);
        when(prepared.executeUpdate()).thenReturn(1);
        var connection = mock(Connection.class);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenReturn(prepared);

        assertThatThrownBy(() -> storeOn(connection).ack(1, 1, false, false, null))
                .hasCauseReference(busy);

        var order = inOrder(statement);
        order.verify(statement).execute("COMMIT");
        order.verify(statement).execute("ROLLBACK");
    }

    @Test
    void aSqlFailureBecomesATaskStoreException() throws SQLException {
        var failure = new SQLException("disk I/O error");
        var statement = mock(Statement.class);
        var connection = connectionFailingWith(statement, failure, true);

        assertThatThrownBy(() -> storeOn(connection).ack(1, 1, false, false, null))
                .isInstanceOf(TaskStoreException.class)
                .hasCauseReference(failure);
    }

    @Test
    void preparedStatementsOptionIsOffByDefaultAndReusesStatementsInAckAllWhenEnabled() throws SQLException {
        var leases = List.of(new LeaseRef(1, 0), new LeaseRef(2, 0), new LeaseRef(3, 0));

        // Default (off): prepares per lease in ackAll.
        var defaultConn = mock(Connection.class);
        var defaultStmt = mock(Statement.class);
        var defaultPs = mock(PreparedStatement.class);
        when(defaultConn.getAutoCommit()).thenReturn(true);
        when(defaultConn.createStatement()).thenReturn(defaultStmt);
        when(defaultConn.prepareStatement(anyString())).thenReturn(defaultPs);
        when(defaultPs.executeUpdate()).thenReturn(1);
        var defaultDs = mock(DataSource.class);
        when(defaultDs.getConnection()).thenReturn(defaultConn);
        var defaultStore =
                SqliteTaskStore.builder().dataSource(defaultDs).namespace("bth").build();
        assertThat(defaultStore.ackAll(leases, true, false)).containsExactly(true, true, true);
        verify(defaultConn, times(3)).prepareStatement(anyString());

        // Enabled: prepares once for the whole batch.
        var prepConn = mock(Connection.class);
        var prepStmt = mock(Statement.class);
        var prepPs = mock(PreparedStatement.class);
        when(prepConn.getAutoCommit()).thenReturn(true);
        when(prepConn.createStatement()).thenReturn(prepStmt);
        when(prepConn.prepareStatement(anyString())).thenReturn(prepPs);
        when(prepPs.executeUpdate()).thenReturn(1);
        var prepDs = mock(DataSource.class);
        when(prepDs.getConnection()).thenReturn(prepConn);
        var prepStore = SqliteTaskStore.builder()
                .dataSource(prepDs)
                .namespace("bth")
                .preparedStatements(true)
                .build();
        assertThat(prepStore.ackAll(leases, true, false)).containsExactly(true, true, true);
        verify(prepConn, times(1)).prepareStatement(anyString());

        // Enabled with keep=false: reuses ackDeleteSql and lazily prepares ackKeyOnlySql once when needed.
        var delConn = mock(Connection.class);
        var delStmt = mock(Statement.class);
        var delPs = mock(PreparedStatement.class);
        var keyOnlyPs = mock(PreparedStatement.class);
        when(delConn.getAutoCommit()).thenReturn(true);
        when(delConn.createStatement()).thenReturn(delStmt);
        when(delConn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            return sql.startsWith("DELETE") ? delPs : keyOnlyPs;
        });
        // Lease 1 deletes directly; lease 2 falls through to key-only; lease 3 misses both.
        when(delPs.executeUpdate()).thenReturn(1, 0, 0);
        when(keyOnlyPs.executeUpdate()).thenReturn(1, 0);
        var delDs = mock(DataSource.class);
        when(delDs.getConnection()).thenReturn(delConn);
        var delStore = SqliteTaskStore.builder()
                .dataSource(delDs)
                .namespace("bth")
                .preparedStatements(true)
                .build();
        assertThat(delStore.ackAll(leases, false, false)).containsExactly(true, true, false);
        verify(delConn, times(2)).prepareStatement(anyString());
        verify(delPs).close();
        verify(keyOnlyPs).close();
    }
}
