package io.nekohasekai.sfa.compose.util

import kotlin.random.Random

/**
 * Short, readable names for user-created objects. The format is
 * `<adjective> <noun>` so a person can say it out loud and type it easily.
 */
object ReadableNames {
    private val adjectives =
        listOf(
            "Amber",
            "Brave",
            "Bright",
            "Calm",
            "Clever",
            "Cool",
            "Cozy",
            "Crisp",
            "Eager",
            "Fancy",
            "Gentle",
            "Gold",
            "Happy",
            "Kind",
            "Lively",
            "Lucky",
            "Mellow",
            "Neat",
            "Noble",
            "Quick",
            "Quiet",
            "Rapid",
            "Silver",
            "Smart",
            "Soft",
            "Sunny",
            "Swift",
            "Tidy",
            "Warm",
            "Wise",
        )

    private val nouns =
        listOf(
            "Badger",
            "Box",
            "Cloud",
            "Comet",
            "Coral",
            "Crane",
            "Dawn",
            "Drift",
            "Falcon",
            "Fern",
            "Fox",
            "Harbor",
            "Heron",
            "Hill",
            "Kite",
            "Lake",
            "Leaf",
            "Lynx",
            "Maple",
            "Moon",
            "Otter",
            "Pine",
            "River",
            "Robin",
            "Rock",
            "Star",
            "Stone",
            "Tide",
            "Willow",
            "Wind",
        )

    fun next(random: Random = Random.Default): String =
        "${adjectives.random(random)} ${nouns.random(random)}"
}
