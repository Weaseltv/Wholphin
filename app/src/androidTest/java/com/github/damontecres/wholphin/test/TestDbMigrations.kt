package com.github.damontecres.wholphin.test

import androidx.room.testing.MigrationTestHelper
import androidx.room.util.useCursor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.damontecres.wholphin.data.AppDatabase
import com.github.damontecres.wholphin.data.Migrations
import org.junit.Assert
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TestDbMigrations {
    private val testDbName = "migration-test"

    @get:Rule
    val helper: MigrationTestHelper =
        MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            AppDatabase::class.java,
        )

    @Test
    fun migrate2To3() = checkMigration(compactServerId = false)

    @Test
    fun migrate2To3WithCompactServerId() = checkMigration(compactServerId = true)

    private fun checkMigration(compactServerId: Boolean) {
        val serverId = UUID.randomUUID().toString()
        val compactId = serverId.replace("-", "")
        val userId = UUID.randomUUID().toString()
        helper.createDatabase(testDbName, 2).apply {
            execSQL(
                "INSERT INTO servers VALUES (?, ?, ?)",
                arrayOf(if (compactServerId) compactId else serverId, "name", "url"),
            )
            execSQL(
                "INSERT INTO users (serverId, id, name, accessToken) VALUES (?, ?, ?, ?)",
                arrayOf(serverId, userId, "username", "token"),
            )
            close()
        }

        val db =
            helper.runMigrationsAndValidate(
                testDbName,
                3,
                true,
                migrations = arrayOf(Migrations.Migrate2to3),
            )

        db.query("SELECT id FROM servers").useCursor { c ->
            Assert.assertTrue(c.moveToFirst())
            Assert.assertEquals(compactId, c.getString(0))
        }
        db.query("SELECT rowId, serverId, id FROM users").useCursor { c ->
            Assert.assertTrue(c.moveToFirst())
            Assert.assertTrue(c.getInt(0) > 0)
            Assert.assertEquals(compactId, c.getString(1))
            Assert.assertEquals(userId.replace("-", ""), c.getString(2))
        }
    }
}
