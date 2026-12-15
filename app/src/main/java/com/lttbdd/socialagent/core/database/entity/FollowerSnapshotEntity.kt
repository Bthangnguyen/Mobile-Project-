package com.lttbdd.socialagent.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.lttbdd.socialagent.core.model.ChannelType

/**
 * Số follower của tài khoản/Page trên một kênh tại một thời điểm (F7, #47), để vẽ đường follower theo thời gian.
 * Hiện mỗi kênh một tài khoản; đa tài khoản theo dõi ở #77.
 */
@Entity(
    tableName = "follower_snapshots",
    indices = [Index(value = ["channel", "capturedAtMillis"])],
)
data class FollowerSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val channel: ChannelType,
    val followers: Int,
    val capturedAtMillis: Long,
)
