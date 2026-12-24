package com.pulscen.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class RefreshSummary(
    val checked: Int,
    val failed: Int,
    val errors: List<String> = emptyList()
)

class PriceRefresher(
    private val repository: AppRepository,
    private val fetcher: PriceFetcher = PriceFetcher()
) {
    suspend fun refreshAll(): RefreshSummary {
        val products = repository.bundle.value?.products.orEmpty()
        if (products.isEmpty()) return RefreshSummary(0, 0)
        val semaphore = Semaphore(MAX_PARALLEL)
        val outcomes = coroutineScope {
            products.map { product ->
                async {
                    semaphore.withPermit {
                        try {
                            FetchOutcome(product.id, product.title, fetcher.fetch(product.url), null)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            FetchOutcome(
                                product.id,
                                product.title,
                                null,
                                error.message ?: "Не удалось обновить цену"
                            )
                        }
                    }
                }
            }.awaitAll()
        }
        val now = Dates.nowIso()
        val fetched = outcomes.filter { it.fetched != null }.associate { it.id to it.fetched!! }
        val failed = outcomes.filter { it.error != null }.associate { it.id to it.error!! }
        repository.update { bundle ->
            bundle.copy(
                products = bundle.products.map { product ->
                    when {
                        fetched.containsKey(product.id) -> product.withFetch(fetched.getValue(product.id), now)
                        failed.containsKey(product.id) -> product.fail(failed.getValue(product.id), now)
                        else -> product
                    }
                }
            )
        }
        val errors = outcomes.mapNotNull { outcome ->
            outcome.error?.let { "${outcome.title}: $it" }
        }
        return RefreshSummary(products.size, failed.size, errors)
    }

    suspend fun refresh(productId: String) {
        val product = repository.bundle.value?.product(productId)
            ?: throw PriceFetchException("Товар не найден")
        val fetched = try {
            fetcher.fetch(product.url)
        } catch (error: Exception) {
            val message = error.message ?: "Не удалось обновить цену"
            repository.update { bundle ->
                bundle.copy(
                    products = bundle.products.map {
                        if (it.id == productId) it.fail(message) else it
                    }
                )
            }
            throw PriceFetchException(message)
        }
        val now = Dates.nowIso()
        repository.update { bundle ->
            bundle.copy(
                products = bundle.products.map {
                    if (it.id == productId) it.withFetch(fetched, now) else it
                }
            )
        }
    }

    suspend fun setManualPrice(productId: String, price: Double): String? {
        if (price <= 0.0 || price >= 1_000_000_000.0) return "Введите корректную цену"
        val exists = repository.bundle.value?.product(productId) != null
        if (!exists) return "Товар не найден"
        repository.update { bundle ->
            bundle.copy(
                products = bundle.products.map {
                    if (it.id == productId) {
                        it.copy(lastError = null, lastCheckedAt = Dates.nowIso())
                            .recordPrice(price)
                    } else {
                        it
                    }
                }
            )
        }
        return null
    }

    private data class FetchOutcome(
        val id: String,
        val title: String,
        val fetched: FetchedProduct?,
        val error: String?
    )

    companion object {
        private const val MAX_PARALLEL = 3
    }
}
