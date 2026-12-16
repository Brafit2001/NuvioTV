package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.domain.model.Stream

// Build every filter off Main with the source update. A key press only selects a page.
internal fun streamsByFilter(streams: List<Stream>): Map<String?, List<Stream>> {
    val groups = streams.groupBy { it.addonName }.mapValues { (_, addonStreams) ->
        addonStreams.groupBy { it.pluginSourceName?.takeIf(String::isNotBlank) ?: it.addonName }
            .entries.sortedBy { it.key.lowercase() }
            .flatMap { it.value }
    }
    return buildMap {
        putAll(groups)
        put(null, groups.values.flatten())
    }
}

internal fun streamProviderHeader(stream: Stream, previous: Stream? = null): String? =
    stream.pluginSourceName?.takeIf {
        it.isNotBlank() && it != stream.addonName &&
            (previous?.addonName != stream.addonName || previous.pluginSourceName != it)
    }
