package eu.kanade.tachiyomi.animesource

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

/**
 * Optional capability for anime extensions that expose a serialized, vertical feed of playable
 * chapters. Extensions that do not implement this interface keep using the classic catalogue and
 * player.
 *
 * @since extensions-lib 17
 */
interface CarouselAnimeSource : AnimeCatalogueSource {
    val carouselConfig: CarouselConfig
        get() = CarouselConfig()

    /**
     * Sections declared by the extension. They can be shown or hidden by the user.
     */
    suspend fun getCarouselSections(): List<CarouselSection> = emptyList()

    /**
     * Main feed. [sectionId] is null for the default mixed feed or one of [getCarouselSections].
     */
    suspend fun getCarouselFeed(
        sectionId: String?,
        page: Int,
        filters: AnimeFilterList,
    ): CarouselPage

    /**
     * Search inside the carousel. [sectionIds] empty means all available sections.
     */
    suspend fun searchCarousel(
        query: String,
        sectionIds: Set<String>,
        page: Int,
        filters: AnimeFilterList,
    ): CarouselPage = CarouselPage(emptyList(), false)

    /**
     * Optional extension action (currently follow/unfollow). Return the new active state.
     */
    suspend fun onCarouselAction(
        item: CarouselFeedItem,
        action: CarouselExtensionAction,
    ): Boolean = false
}

data class CarouselConfig(
    val actions: List<CarouselRailAction> = CarouselRailAction.defaultActions,
    val supportsFollow: Boolean = false,
)

enum class CarouselRailAction {
    Profile,
    Library,
    Download,
    Share,
    ;

    companion object {
        val defaultActions = listOf(Profile, Library, Download, Share)
    }
}

enum class CarouselExtensionAction {
    Follow,
}

data class CarouselSection(
    val id: String,
    val title: String,
)

data class CarouselFeedItem(
    val feedItemId: String,
    val entryUrl: String,
    val episodeUrl: String,
    val title: String,
    val entryTitle: String,
    val coverUrl: String? = null,
    val episodeNumber: Float = -1f,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val sectionId: String? = null,
    val thumbnailUrl: String? = null,
)

data class CarouselPage(
    val items: List<CarouselFeedItem>,
    val hasNextPage: Boolean = false,
)
