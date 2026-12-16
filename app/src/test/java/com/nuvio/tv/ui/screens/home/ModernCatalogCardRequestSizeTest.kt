package com.nuvio.tv.ui.screens.home

import android.content.Context
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.nuvio.tv.core.image.CustomPosterFallbackInterceptor
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import io.mockk.mockk
import com.nuvio.tv.ui.util.StableList
import org.junit.Assert.assertEquals
import org.junit.Test

class ModernCatalogCardRequestSizeTest {

    private val posterWidth = 140.dp
    private val posterHeight = 210.dp
    private val landscapeWidth = 280.dp
    private val landscapeHeight = 158.dp

    @Test
    fun `collapsed poster decodes at the poster width even with backdrop expand on`() {
        val width = catalogCardTargetWidth(
            cardWidth = posterWidth,
            cardHeight = posterHeight,
            useLandscapeOverlayTreatment = false,
            expandEnabled = true,
            isBackdropExpanded = false
        )

        assertEquals(posterWidth, width)
    }

    @Test
    fun `expanded backdrop decodes at the 16 by 9 width of the card height`() {
        val width = catalogCardTargetWidth(
            cardWidth = posterWidth,
            cardHeight = posterHeight,
            useLandscapeOverlayTreatment = false,
            expandEnabled = true,
            isBackdropExpanded = true
        )

        assertEquals(posterHeight * (16f / 9f), width)
    }

    @Test
    fun `landscape cards keep their width when expanded`() {
        val width = catalogCardTargetWidth(
            cardWidth = landscapeWidth,
            cardHeight = landscapeHeight,
            useLandscapeOverlayTreatment = true,
            expandEnabled = true,
            isBackdropExpanded = true
        )

        assertEquals(landscapeWidth, width)
    }

    @Test
    fun `expanded flag is ignored when backdrop expand is off`() {
        val width = catalogCardTargetWidth(
            cardWidth = posterWidth,
            cardHeight = posterHeight,
            useLandscapeOverlayTreatment = false,
            expandEnabled = false,
            isBackdropExpanded = true
        )

        assertEquals(posterWidth, width)
    }

    // Prefetches and the card build the memory-cache key from these sizes; Coil only hits the
    // prefetched entry when both ask for the same width and height.
    @Test
    fun `row prefetch asks for the same size as the collapsed card it warms`() {
        val metrics = catalogItem().catalogCardMetrics(
            useLandscapePosters = false,
            portraitCardWidth = posterWidth,
            portraitCardHeight = posterHeight,
            landscapeCardWidth = landscapeWidth,
            landscapeCardHeight = landscapeHeight
        )
        val cardWidth = catalogCardTargetWidth(
            cardWidth = metrics.width,
            cardHeight = metrics.height,
            useLandscapeOverlayTreatment = false,
            expandEnabled = true,
            isBackdropExpanded = false
        )

        // The prefetch warms the poster at the poster card size, which is what the collapsed card decodes.
        assertEquals(posterWidth, metrics.width)
        assertEquals(posterHeight, metrics.height)
        assertEquals(metrics.width, cardWidth)
    }

    @Test
    fun `landscape prefetch warms the custom poster with its backdrop fallback`() {
        val item = catalogItem().copy(
            metaPreview = MetaPreview(
                id = "a", type = ContentType.MOVIE, name = "A",
                poster = "poster.jpg", posterShape = PosterShape.POSTER, background = "backdrop.jpg",
                logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList(),
                landscapePoster = "landscape.jpg", rawPosterUrl = "original.jpg"
            )
        )
        val context = mockk<Context>(relaxed = true)
        val prefetch = requireNotNull(item.catalogPrefetchRequest(
            context, Density(1f), true, false, posterWidth, posterHeight, landscapeWidth, landscapeHeight
        ))
        val card = catalogImageRequest(context, "landscape.jpg", 280, 158, "backdrop.jpg")

        assertEquals(card.data, prefetch.data)
        assertEquals(card.memoryCacheKey, prefetch.memoryCacheKey)
        assertEquals(card.memoryCacheKeyExtras, prefetch.memoryCacheKeyExtras)
        assertEquals("backdrop.jpg", prefetch.memoryCacheKeyExtras[CustomPosterFallbackInterceptor.FALLBACK_URL_KEY])
    }

    private fun catalogItem(): ModernCarouselItem = ModernCarouselItem(
        key = "movie:a",
        title = "A",
        subtitle = null,
        imageUrl = "https://img.test/p.jpg",
        heroPreview = HeroPreview(
            title = "A",
            logo = null,
            description = null,
            contentTypeText = null,
            yearText = null,
            imdbText = null,
            genres = StableList(),
            poster = null,
            backdrop = null,
            imageUrl = null
        ),
        payload = ModernPayload.Catalog(
            focusKey = "movie:a",
            itemId = "a",
            itemType = "movie",
            addonBaseUrl = "https://example.test/manifest.json",
            trailerTitle = "A",
            trailerReleaseInfo = null,
            trailerApiType = "movie"
        )
    )
}
