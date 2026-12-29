package com.app.listbook.extension

import com.app.listbook.model.Book
import com.app.listbook.model.Chapter
import com.app.listbook.model.ChapterContent

/**
 * Contrato que debe implementar cualquier extensión/fuente de libros.
 * Mas adelante se pueden cargar extensiones externas; por ahora se registran en código.
 */
interface BookSource {
    val id: String
    val name: String
    val language: String
    val description: String
    val baseUrl: String get() = ""

    suspend fun getPopular(page: Int = 1): List<Book>
    suspend fun search(query: String, page: Int = 1): List<Book>
    suspend fun getBookDetails(bookId: String): Book?
    suspend fun getChapters(bookId: String): List<Chapter>
    suspend fun getChapterContent(bookId: String, chapterId: String): ChapterContent?
}
