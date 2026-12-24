package com.pulscen.app.data

import android.content.Context
import com.pulscen.app.BuildConfig

data class GitHubConfig(
    val owner: String = BuildConfig.GITHUB_OWNER,
    val repo: String = BuildConfig.GITHUB_REPO,
    val branch: String = "main"
) {
    val isConfigured: Boolean get() = SupabaseAuth.isConfigured
    val pagesUrl: String get() = "https://${owner.lowercase()}.github.io/$repo/"
    val repoUrl: String get() = "https://github.com/$owner/$repo"
    val normalizedBranch: String get() = branch.trim().ifBlank { "main" }
}

/**
 * Настройки синхронизации. Токен GitHub в приложении не хранится и в сборку
 * не встраивается: запись идёт через защищённую серверную функцию Supabase.
 */
class SyncPrefs(@Suppress("UNUSED_PARAMETER") context: Context) {
    fun load(): GitHubConfig = GitHubConfig()
}
