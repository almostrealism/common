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

package io.flowtree.controller;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Tests the column migration every {@link ControllerDatabase} shares: a column
 * already present is no failure, and a column that cannot be added is one.
 */
public class ControllerDatabaseTest extends TestSuiteBase {

    /** A database of one table, migrated by the given statement. */
    private static class SampleDatabase extends ControllerDatabase {
        /** The column migration to apply. */
        private final String migration;

        /** Creates the database in {@code dir}, to be migrated by {@code migration}. */
        SampleDatabase(File dir, String migration) {
            super(new File(dir, "sample").getAbsolutePath());
            this.migration = migration;
        }

        @Override
        protected void prepare() throws SQLException {
            try (Statement stmt = connection().createStatement()) {
                stmt.execute("CREATE TABLE IF NOT EXISTS sample (id INTEGER)");
            }
            addColumns(migration);
        }
    }

    /**
     * Adding a column opens the database, and so does adding it again.
     *
     * @throws IOException if the directory cannot be created
     */
    @Test(timeout = 30000)
    public void aColumnAlreadyPresentIsLeftAlone() throws IOException {
        File dir = Files.createTempDirectory("controller-db").toFile();
        dir.deleteOnExit();
        for (int i = 0; i < 2; i++) {
            SampleDatabase database = new SampleDatabase(dir,
                    "ALTER TABLE sample ADD COLUMN IF NOT EXISTS label VARCHAR(16)");
            try {
                Assert.assertTrue("opening " + i, database.initialize());
            } finally {
                database.close();
            }
        }
    }

    /**
     * A migration that fails leaves the database closed, so no query runs
     * against a table without the column.
     *
     * @throws IOException if the directory cannot be created
     */
    @Test(timeout = 30000)
    public void aColumnThatCannotBeAddedLeavesTheDatabaseClosed() throws IOException {
        File dir = Files.createTempDirectory("controller-db").toFile();
        dir.deleteOnExit();
        SampleDatabase database = new SampleDatabase(dir,
                "ALTER TABLE sample ADD COLUMN IF NOT EXISTS label NOSUCHTYPE");
        Assert.assertFalse(database.initialize());
        Assert.assertFalse(database.isOpen());
    }
}
