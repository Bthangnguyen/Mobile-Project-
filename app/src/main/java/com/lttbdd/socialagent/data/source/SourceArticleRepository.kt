package com.lttbdd.socialagent.data.source

import com.lttbdd.socialagent.core.model.SourceArticle

/**
 * Đọc và giữ bài nguồn cho tính năng Nhập bằng URL (F3, Issue #58).
 * Màn Tạo bài dùng để đọc bài và lưu theo `TopicBrief.id`;
 * [SourceAttachingContentAgent] dùng để lấy lại khi agent chạy.
 */
interface SourceArticleRepository {

    /** Tải và trích bài từ [url]. Ném [ArticleFetchException] với lý do an toàn khi không đọc được. */
    suspend fun read(url: String): SourceArticle

    /** Lưu [article] theo [key] (khoá phiên Tạo bài hoặc `TopicBrief.id`). */
    suspend fun save(key: String, article: SourceArticle)

    /** Bài đã lưu theo [key], hoặc `null`. */
    suspend fun find(key: String): SourceArticle?
}

class DefaultSourceArticleRepository(
    private val fetcher: ArticleFetcher,
    private val store: SourceArticleStore,
) : SourceArticleRepository {

    override suspend fun read(url: String): SourceArticle = fetcher.fetch(url)

    override suspend fun save(key: String, article: SourceArticle) = store.put(key, article)

    override suspend fun find(key: String): SourceArticle? = store.get(key)
}
