package tachiyomi.domain.category.anime.interactor

import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.repository.AnimeCategoryRepository
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.model.CategoryUpdate
import tachiyomi.domain.library.service.LibraryPreferences

class HideAnimeCategory(
    private val categoryRepository: AnimeCategoryRepository,
    private val libraryPreferences: LibraryPreferences,
) {

    suspend fun await(category: Category) = withNonCancellableContext {
        // The «Aniyomi videos» shelf is permanent, so it stays visible like every other tab.
        if (category.id == libraryPreferences.animeVideosCategoryId().get()) {
            return@withNonCancellableContext RenameAnimeCategory.Result.Success
        }

        val update = CategoryUpdate(
            id = category.id,
            hidden = !category.hidden,
        )

        try {
            categoryRepository.updatePartialAnimeCategory(update)
            RenameAnimeCategory.Result.Success
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            Result.InternalError(e)
        }
    }

    sealed class Result {
        data object Success : Result()
        data class InternalError(val error: Throwable) : Result()
    }
}
