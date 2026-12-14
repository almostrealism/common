/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.fs;

import io.almostrealism.db.DatabaseConnection;
import io.almostrealism.db.Query;
import io.flowtree.Server;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Starts a real {@link OutputServer} for tests, backed by a private in-memory
 * HSQLDB database and listening on an ephemeral port chosen by the operating
 * system. Each call to {@link #databaseUri()} names a fresh database, so tests
 * never see each other's rows, and no fixed port or external service is needed.
 *
 * <p>{@link OutputServer#init} registers the started server as the JVM-wide
 * current server; tests that use this fixture snapshot and restore that
 * singleton through {@link OutputServerState}. Every started server runs an
 * accept thread on a listening socket; tests must {@link OutputServer#close()}
 * each one when they finish so neither outlives the test.
 */
final class LocalOutputServer {

	/** The JDBC driver class name {@link OutputServer} uses for its embedded HSQLDB. */
	static final String DRIVER = "org.hsqldb.jdbcDriver";

	/** Source of the unique suffix that keeps each in-memory database private. */
	private static final AtomicInteger DATABASES = new AtomicInteger();

	/** Not instantiable; all access is through the static methods. */
	private LocalOutputServer() {
	}

	/**
	 * Returns the JDBC URI of an in-memory database no other caller has used.
	 *
	 * @return a fresh {@code jdbc:hsqldb:mem:} URI
	 */
	static String databaseUri() {
		return "jdbc:hsqldb:mem:flowtree-fs-test-" + DATABASES.incrementAndGet();
	}

	/**
	 * Returns the configuration that points an {@link OutputServer} at the given
	 * in-memory database and lets the operating system choose its port.
	 *
	 * @param databaseUri the JDBC URI of the database to use
	 * @return the server properties
	 */
	static Properties properties(String databaseUri) {
		Properties p = new Properties();
		p.setProperty("db.driver", DRIVER);
		p.setProperty("db.uri", databaseUri);
		p.setProperty("db.user", "sa");
		p.setProperty("db.password", "");
		p.setProperty("db.server.port", "0");
		return p;
	}

	/**
	 * Starts a server on a fresh in-memory database.
	 *
	 * @return the started server, already registered as the current server
	 * @throws IOException if the server socket cannot be bound
	 */
	static OutputServer start() throws IOException {
		return start(properties(databaseUri()));
	}

	/**
	 * Starts a server with the given properties. The output table is created with
	 * the binary column type HSQLDB understands, the same type {@link OutputServer}
	 * selects when it starts its own embedded HSQLDB; the shared column-type
	 * setting is restored afterwards.
	 *
	 * @param p the server properties
	 * @return the started server, already registered as the current server
	 * @throws IOException if the server socket cannot be bound
	 */
	static OutputServer start(Properties p) throws IOException {
		return start(p, null);
	}

	/**
	 * Starts a server on a fresh in-memory database, owned by a passive node
	 * server that binds no socket and has no peers (see {@link #passiveNodeServer()}).
	 * Operations that announce resources to peers, or ask peers for chunks, run
	 * against that node server and find nobody to talk to.
	 *
	 * @return the started server, already registered as the current server
	 * @throws IOException if either server cannot be started
	 */
	static OutputServer startWithNodeServer() throws IOException {
		return start(properties(databaseUri()), passiveNodeServer());
	}

	/**
	 * Starts a server with the given properties and owning node server. The
	 * output table is created with the binary column type HSQLDB understands, the
	 * same type {@link OutputServer} selects when it starts its own embedded
	 * HSQLDB; the shared column-type setting is restored afterwards.
	 *
	 * @param p          the server properties
	 * @param nodeServer the node server that owns the output server, or {@code null}
	 * @return the started server, already registered as the current server
	 * @throws IOException if the server socket cannot be bound
	 */
	static OutputServer start(Properties p, Server nodeServer) throws IOException {
		String previous = DatabaseConnection.bytea;
		DatabaseConnection.bytea = DatabaseConnection.hsqldbBytea;

		try {
			return new OutputServer(p, nodeServer);
		} finally {
			DatabaseConnection.bytea = previous;
		}
	}

	/**
	 * Builds a passive node server: it binds no socket, starts no nodes and knows
	 * no peers.
	 *
	 * @return the node server
	 * @throws IOException if the server cannot be constructed
	 */
	static Server passiveNodeServer() throws IOException {
		Properties config = new Properties();
		config.setProperty("server.port", "-1");
		config.setProperty("nodes.initial", "0");
		config.setProperty("servers.total", "0");
		return new Server(config);
	}

	/**
	 * Executes SQL directly against an in-memory database, for setting up rows or
	 * tables that a test needs to exist before or alongside the server.
	 *
	 * @param databaseUri the JDBC URI of the database
	 * @param sql         the statements to execute, in order
	 * @throws SQLException if any statement fails
	 */
	static void execute(String databaseUri, String... sql) throws SQLException {
		try (Connection c = DriverManager.getConnection(databaseUri, "sa", "");
			 Statement s = c.createStatement()) {
			for (String statement : sql) {
				s.executeUpdate(statement);
			}
		}
	}

	/**
	 * Selects two columns of the server's output table for the rows matching a
	 * condition, through the server's own query path.
	 *
	 * @param server    the server to query
	 * @param keyColumn the column whose values become the keys of the result
	 * @param column    the column whose values become the values of the result
	 * @param condition the SQL condition rows must match, or {@code null} for all rows
	 * @return the matching rows, keyed by {@code keyColumn}
	 */
	static Map select(OutputServer server, String keyColumn, String column, String condition) {
		return server.getDatabaseConnection().executeQuery(
				new Query(server.getTable(), keyColumn, column, condition));
	}

	/**
	 * Returns the resource chunks stored in the server's database under a URI.
	 *
	 * @param server the server to query
	 * @param uri    the URI the chunks are stored under
	 * @return the chunk bytes, keyed by chunk index
	 */
	static Map chunks(OutputServer server, String uri) {
		return select(server, DatabaseConnection.indexColumn, DatabaseConnection.dataColumn,
				DatabaseConnection.uriColumn + " = '" + uri + "'");
	}
}
