package dev.narratr.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "projects")
internal data class ProjectRow(
    @PrimaryKey val id: String,
    val updatedAt: Long,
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

@Dao
internal interface ProjectDao {
    @Query("SELECT * FROM projects ORDER BY updatedAt DESC, id")
    fun observeProjects(): Flow<List<ProjectRow>>

    @Query("SELECT * FROM projects WHERE id = :id")
    fun observeProject(id: String): Flow<ProjectRow?>

    @Query("SELECT * FROM projects ORDER BY updatedAt DESC, id")
    suspend fun projects(): List<ProjectRow>

    @Query("SELECT * FROM projects WHERE id = :id")
    suspend fun project(id: String): ProjectRow?

    @Query("SELECT * FROM project_snapshot_parts WHERE projectId = :id ORDER BY part")
    suspend fun snapshotParts(id: String): List<ProjectSnapshotPart>

    @Upsert
    suspend fun putProject(project: ProjectRow)

    @Query("DELETE FROM project_snapshot_parts WHERE projectId = :id")
    suspend fun deleteSnapshotParts(id: String)

    @Insert
    suspend fun putSnapshotParts(parts: List<ProjectSnapshotPart>)
}

@Database(
    entities = [ProjectRow::class, ProjectSnapshotPart::class],
    version = 1,
    exportSchema = false,
)
internal abstract class ProjectDatabase : RoomDatabase() {
    abstract fun projects(): ProjectDao
}
