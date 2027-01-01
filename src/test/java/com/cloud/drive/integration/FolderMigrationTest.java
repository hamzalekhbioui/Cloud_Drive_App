package com.cloud.drive.integration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FolderMigrationTest {
    @Test
    void v20RejectsDamagedDataWithoutRewritingItAndProtectsValidReferences() {
        try (var postgres = new PostgreSQLContainer("postgres:16.4-alpine")) {
            postgres.start();
            var dataSource = new DriverManagerDataSource(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            var db = new JdbcTemplate(dataSource);
            Flyway.configure().dataSource(dataSource).target("19").load().migrate();
            var upgrade = Flyway.configure().dataSource(dataSource).target("20").load();

            db.update("""
                    INSERT INTO folders(id, name, user_id, team_id, parent_id) VALUES
                    (1, 'root', 'alice', NULL, NULL), (2, 'child', 'alice', NULL, 999),
                    (3, 'team', 'bob', 8, NULL), (4, 'shared', 'alice', 8, 3)
                    """);
            db.update("INSERT INTO files(id, user_id, folder_id) VALUES (10, 'alice', 999)");
            assertThatThrownBy(upgrade::migrate).isInstanceOf(FlywayException.class)
                    .hasStackTraceContaining("Folder 2 has a missing or out-of-scope parent");
            assertThat(db.queryForObject("SELECT parent_id FROM folders WHERE id=2", Long.class)).isEqualTo(999);
            db.update("UPDATE folders SET parent_id=3 WHERE id=2");
            assertThatThrownBy(upgrade::migrate).hasStackTraceContaining("out-of-scope parent");
            db.update("UPDATE folders SET parent_id=1 WHERE id=2");
            assertThatThrownBy(upgrade::migrate).hasStackTraceContaining("File 10 has a missing or out-of-scope folder");
            db.update("UPDATE files SET folder_id=2 WHERE id=10");
            db.update("UPDATE folders SET parent_id=2 WHERE id=1");
            assertThatThrownBy(upgrade::migrate).hasStackTraceContaining("cycle in its ancestry");
            db.update("UPDATE folders SET parent_id=NULL WHERE id=1");

            upgrade.migrate();
            assertThat(db.queryForObject("SELECT count(*) FROM folders", Long.class)).isEqualTo(4);
            assertThatThrownBy(() -> db.update("UPDATE folders SET parent_id=1 WHERE id=1"))
                    .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("ck_folders_not_self_parent");
            assertThatThrownBy(() -> db.update("UPDATE folders SET parent_id=999 WHERE id=2"))
                    .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("fk_folders_parent");
            assertThatThrownBy(() -> db.update("UPDATE files SET folder_id=999 WHERE id=10"))
                    .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("fk_files_folder");
            assertThatThrownBy(() -> db.update("DELETE FROM folders WHERE id=1"))
                    .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("fk_folders_parent");
            assertThatThrownBy(() -> db.update("DELETE FROM folders WHERE id=2"))
                    .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("fk_files_folder");
            db.update("UPDATE files SET folder_id=NULL WHERE id=10");
            assertThat(db.update("DELETE FROM folders WHERE id=2")).isOne();
            assertThat(db.queryForObject("SELECT count(*) FROM files", Long.class)).isOne();
        }
    }
}
