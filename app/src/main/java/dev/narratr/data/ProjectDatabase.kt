package dev.narratr.data

import android.database.Cursor
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "projects")
internal data class ProjectRow(
    @PrimaryKey val id: String,
    val updatedAt: Long,
    val title: String? = null,
    val durationFrames: Long? = null,
    val sectionCount: Int? = null,
)

// Keeping each payload row below the CursorWindow limit allows histories and long books
// to grow without an individual SQLite row becoming unreadable on older Android devices.
@Entity(
    tableName = "project_snapshot_parts",
    primaryKeys = ["projectId", "part"],
    foreignKeys = [ForeignKey(
        entity = ProjectRow::class,
        parentColumns = ["id"],
        childColumns = ["projectId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
internal data class ProjectSnapshotPart(val projectId: String, val part: Int, val bytes: ByteArray)

@Entity(
    tableName = "project_playheads",
    primaryKeys = ["projectId", "revision"],
    foreignKeys = [ForeignKey(
        entity = ProjectRow::class,
        parentColumns = ["id"],
        childColumns = ["projectId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
internal data class ProjectPlayhead(
    val projectId: String,
    val revision: Int,
    val frame: Long,
    val takeIndex: Int?,
    val sourceFrame: Long,
    val outputAdjustment: Long,
    val referenceRate: Double,
)

@Dao
internal interface ProjectDao {
    @Query("SELECT * FROM projects ORDER BY updatedAt DESC, id")
    fun observeProjects(): Flow<List<ProjectRow>>

    @Query("SELECT * FROM projects WHERE id = :id")
    fun observeProject(id: String): Flow<ProjectRow?>

    @Query("SELECT * FROM projects WHERE id = :id")
    suspend fun project(id: String): ProjectRow?

    @Query("SELECT * FROM projects ORDER BY updatedAt DESC, id")
    suspend fun projects(): List<ProjectRow>

    @Query("SELECT id FROM projects ORDER BY updatedAt DESC, id")
    suspend fun projectIds(): List<String>

    @Query("SELECT bytes FROM project_snapshot_parts WHERE projectId = :id ORDER BY part")
    fun snapshotParts(id: String): Cursor

    @Upsert
    suspend fun putProject(project: ProjectRow)

    @Query("DELETE FROM project_snapshot_parts WHERE projectId = :id")
    suspend fun deleteSnapshotParts(id: String)

    @Insert
    fun putSnapshotPart(part: ProjectSnapshotPart)

    @Query("SELECT * FROM project_playheads WHERE projectId = :id ORDER BY revision")
    suspend fun playheads(id: String): List<ProjectPlayhead>

    @Upsert
    suspend fun putPlayheads(playheads: List<ProjectPlayhead>)

    @Query("UPDATE projects SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touchProject(id: String, updatedAt: Long)

    @Query("DELETE FROM project_playheads WHERE projectId = :id")
    suspend fun deletePlayheads(id: String)
}

@Database(
    entities = [ProjectRow::class, ProjectSnapshotPart::class, ProjectPlayhead::class],
    version = 3,
    exportSchema = false,
)
internal abstract class ProjectDatabase : RoomDatabase() {
    abstract fun projects(): ProjectDao
}

internal val PROJECT_SUMMARIES_MIGRATION = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE projects ADD COLUMN title TEXT")
        db.execSQL("ALTER TABLE projects ADD COLUMN durationFrames INTEGER")
        db.execSQL("ALTER TABLE projects ADD COLUMN sectionCount INTEGER")
    }
}

internal val PROJECT_PLAYHEADS_MIGRATION = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS project_playheads (
                projectId TEXT NOT NULL, revision INTEGER NOT NULL, frame INTEGER NOT NULL, takeIndex INTEGER,
                sourceFrame INTEGER NOT NULL, outputAdjustment INTEGER NOT NULL, referenceRate REAL NOT NULL,
                PRIMARY KEY (projectId, revision), FOREIGN KEY (projectId) REFERENCES projects(id) ON DELETE CASCADE
            )
        """.trimIndent())
    }
}
