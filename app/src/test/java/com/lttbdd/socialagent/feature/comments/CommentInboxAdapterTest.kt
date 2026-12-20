package com.lttbdd.socialagent.feature.comments

import android.app.Application
import android.content.Context
import android.view.ContextThemeWrapper
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.Comment
import com.lttbdd.socialagent.core.model.CommentCategory
import com.lttbdd.socialagent.core.model.CommentStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "vi")
class CommentInboxAdapterTest {
    @Test
    fun recycledRowShowsCurrentCategoryAndProcessingStatus() {
        val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_SocialAgent)
        val holder = CommentInboxAdapter().onCreateViewHolder(FrameLayout(context), 0)
        val comment = Comment("1", ChannelType.FACEBOOK, "post", "Lan", "Hay", 0L, status = CommentStatus.REPLIED)
        val category = holder.itemView.findViewById<TextView>(R.id.category)
        val status = holder.itemView.findViewById<TextView>(R.id.status)

        holder.bind(CommentInboxItem(comment.copy(category = CommentCategory.PRAISE), null))
        assertEquals("Khen", category.text.toString())
        holder.bind(CommentInboxItem(comment, null))
        assertEquals("Chưa phân loại", category.text.toString())
        assertEquals("Đã trả lời", status.text.toString())
    }
}
