package com.app.listbook.model

data class Book(
    val id: String,
    val sourceId: String,
    val title: String,
    val author: String,
    val coverUrl: String? = null,
    val description: String = "",
    val language: String = "es",
    val subjects: List<String> = emptyList()
)

data class Chapter(
    val id: String,
    val bookId: String,
    val title: String,
    val index: Int
)

data class ChapterContent(
    val chapterId: String,
    val paragraphs: List<String>
)
