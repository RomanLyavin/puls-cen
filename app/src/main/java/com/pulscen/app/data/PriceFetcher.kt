package com.pulscen.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.util.Locale

class PriceFetchException(message: String) : Exception(message)

class PriceFetcher {
    private val client = HttpClients.browsers

    private val userAgents = listOf(
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Mozilla/5.0 (Linux; Android 10; SM-A505U) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    )

    private val browserHeaders = mapOf(
        "User-Agent" to MOBILE_UA,
        "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        "Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.7,en;q=0.6",
        "Cache-Control" to "no-cache",
        "Pragma" to "no-cache"
    )

    suspend fun fetch(url: String): FetchedProduct = withContext(Dispatchers.IO) {
        val normalized = url.trim()
        if (!normalized.startsWith("https://", ignoreCase = true)) {
            throw PriceFetchException("Ссылка должна начинаться с https://")
        }
        val marketplace = Marketplace.detect(normalized)
        val article = PriceParser.extractArticle(normalized, marketplace)
        if ((marketplace == Marketplace.WB || marketplace == Marketplace.OZON) && article == null) {
            throw PriceFetchException(
                "Не удалось найти артикул товара в ссылке. Введите цену вручную."
            )
        }
        when (marketplace) {
            Marketplace.WB -> fetchWildberries(normalized, article!!)
            Marketplace.OZON -> fetchOzon(normalized, article!!)
            Marketplace.OTHER -> fetchGeneric(normalized)
        }
    }

    private fun fetchWildberries(url: String, article: String): FetchedProduct {
        val headers = browserHeaders + mapOf(
            "Accept" to "application/json, text/plain, */*",
            "Origin" to "https://www.wildberries.ru",
            "Referer" to "https://www.wildberries.ru/"
        )
        val endpoints = listOf(
            "https://card.wb.ru/cards/v2/detail?appType=1&curr=rub&dest=-1257786&spp=30&nm=$article",
            "https://card.wb.ru/cards/v4/detail?appType=1&curr=rub&dest=-1257786&spp=30&nm=$article",
            "https://card.wb.ru/cards/detail?appType=1&curr=rub&dest=-1257786&spp=30&nm=$article"
        )
        var lastCode = 0
        for (endpoint in endpoints) {
            val page = get(endpoint, headers)
            lastCode = page.code
            if (page.code == 200) {
                val parsed = PriceParser.parseWildberries(page.body, article)
                if (parsed != null) {
                    return parsed.copy(
                        article = parsed.article ?: article,
                        imageUrl = parsed.imageUrl ?: PriceParser.wbImageUrl(article)
                    )
                }
            }
        }

        // Иногда API закрыт, но страница ещё отдаёт JSON-LD/OpenGraph.
        val page = get(url, browserHeaders)
        lastCode = page.code
        val generic = if (page.code == 200) PriceParser.parseGeneric(page.body, url) else null
        if (generic != null) {
            return generic.copy(
                article = article,
                marketplace = Marketplace.WB,
                imageUrl = generic.imageUrl ?: PriceParser.wbImageUrl(article)
            )
        }

        val alternativeHeaders = browserHeaders + mapOf(
            "User-Agent" to userAgents.random(),
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.7,en;q=0.6"
        )
        val page2 = get(url, alternativeHeaders)
        lastCode = page2.code
        val generic2 = if (page2.code == 200) PriceParser.parseGeneric(page2.body, url) else null
        if (generic2 != null) {
            return generic2.copy(
                article = article,
                marketplace = Marketplace.WB,
                imageUrl = generic2.imageUrl ?: PriceParser.wbImageUrl(article)
            )
        }

        throw PriceFetchException(
            if (lastCode == 403 || lastCode == 498 || lastCode == 429) {
                "Wildberries не отдал цену: сработала защита от запросов. Введите цену вручную."
            } else {
                "Не удалось получить цену Wildberries (код $lastCode). Введите цену вручную."
            }
        )
    }

    private fun fetchOzon(url: String, article: String): FetchedProduct {
        val apiHeaders = browserHeaders + mapOf(
            "Accept" to "application/json, text/plain, */*",
            "x-o3-app-name" to "dweb_client",
            "Referer" to "https://www.ozon.ru/product/$article/",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin"
        )
        val desktopHeaders = apiHeaders + mapOf(
            "User-Agent" to DESKTOP_UA,
            "Accept" to "application/json, text/plain, */*"
        )
        val endpoints = listOf(
            "https://www.ozon.ru/api/entrypoint-api.bx/page/json/v2?url=/product/$article/",
            "https://www.ozon.ru/api/composer-api.bx/page/json/v2?url=/product/$article/",
            "https://ozon.ru/api/entrypoint-api.bx/page/json/v2?url=/product/$article/"
        )
        var lastCode = 0
        for (endpoint in endpoints) {
            val page = get(endpoint, desktopHeaders)
            lastCode = page.code
            if (page.code == 200) {
                val parsed = PriceParser.parseOzon(page.body)
                if (parsed != null) {
                    return parsed.copy(article = article, marketplace = Marketplace.OZON)
                }
            } else if (page.code == 403) {
                val alternativeHeaders = apiHeaders + mapOf(
                    "User-Agent" to userAgents.random(),
                    "Accept" to "application/json, text/plain, */*"
                )
                val page2 = get(endpoint, alternativeHeaders)
                lastCode = page2.code
                if (page2.code == 200) {
                    val parsed = PriceParser.parseOzon(page2.body)
                    if (parsed != null) {
                        return parsed.copy(article = article, marketplace = Marketplace.OZON)
                    }
                }
            }
        }

        // Если API не сработало, попробуем получить страницу напрямую.
        val page = get(url, browserHeaders)
        lastCode = page.code
        if (page.code == 200) {
            val generic = PriceParser.parseGeneric(page.body, url)
            if (generic != null) {
                return generic.copy(article = article, marketplace = Marketplace.OZON)
            }
            val manualPrice = extractPriceFromHtml(page.body)
            if (manualPrice != null) {
                return FetchedProduct(
                    title = "Товар Ozon",
                    price = manualPrice,
                    imageUrl = null,
                    article = article,
                    marketplace = Marketplace.OZON,
                    currency = "RUB"
                )
            }
        }

        throw PriceFetchException(
            if (lastCode == 403 || lastCode == 307 || lastCode == 429 || lastCode == 503) {
                "Ozon не отдал цену: сработала защита от запросов. Введите цену вручную."
            } else {
                "Не удалось получить цену Ozon (код $lastCode). Введите цену вручную."
            }
        )
    }

    private fun extractPriceFromHtml(html: String): Double? {
        val patterns = listOf(
            Regex("""<[^>]*class[^>]*price[^>]*>\s*(\d[\d\s.,]*)""", RegexOption.IGNORE_CASE),
            Regex("""data-price[\s=]*['"](\d[\d\s.,]*)['"]""", RegexOption.IGNORE_CASE),
            Regex("""(\d[\d\s.,]*)\s*₽\s*за\s*1\s*шт""", RegexOption.IGNORE_CASE),
            Regex("""(\d[\d\s.,]*)\s*₽""", RegexOption.IGNORE_CASE),
            Regex(
                """<meta[^>]*property=["']og:price:amount["'][^>]*content=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE
            ),
            Regex(""""price"\s*:\s*"([0-9][0-9\s.,]*)"""", RegexOption.IGNORE_CASE)
        )
        for (pattern in patterns) {
            val match = pattern.find(html) ?: continue
            val price = PriceParser.normalizePrice(match.groupValues.getOrNull(1))
            if (price != null) return price
        }
        return null
    }

    private fun fetchGeneric(url: String): FetchedProduct {
        val variants = listOf(
            browserHeaders,
            browserHeaders + mapOf("User-Agent" to userAgents.random()),
            browserHeaders + mapOf("Accept" to "text/html,application/json;q=0.9,*/*;q=0.8")
        )
        var lastCode = 0
        for (headers in variants) {
            val page = get(url, headers)
            lastCode = page.code
            if (page.code != 200) continue
            val product = PriceParser.parseGeneric(page.body, url)
            if (product != null) return product
        }
        throw PriceFetchException(
            if (lastCode == 200) {
                "На странице не найдена цена. Возможно, сайт защищён от ботов. Введите цену вручную."
            } else {
                "Сайт ответил кодом $lastCode. Введите цену вручную."
            }
        )
    }

    private fun get(url: String, headers: Map<String, String>, maxAttempts: Int = 2): Page {
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            val builder = Request.Builder().url(url).get()
            headers.forEach { (name, value) -> builder.header(name, value) }
            try {
                client.newCall(builder.build()).execute().use { response ->
                    val body = readBodyLimited(response)
                    if ((response.code == 429 || response.code == 503) && attempt < maxAttempts) {
                        Thread.sleep(350L * attempt)
                        return@use
                    }
                    return Page(response.code, body)
                }
            } catch (error: PriceFetchException) {
                throw error
            } catch (error: Exception) {
                lastError = error
                if (attempt < maxAttempts) {
                    runCatching { Thread.sleep(250L * attempt) }
                }
            }
        }
        throw PriceFetchException(
            "Не удалось открыть ссылку: ${lastError?.message ?: "сетевая ошибка"}"
        )
    }

    private fun readBodyLimited(response: Response): String {
        val body = response.body ?: return ""
        val input = body.byteStream()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_BODY_BYTES) {
                throw PriceFetchException("Ответ сайта слишком большой")
            }
            output.write(buffer, 0, read)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private data class Page(val code: Int, val body: String)

    companion object {
        private const val MAX_BODY_BYTES = 3 * 1024 * 1024
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
