package com.rumi.hermesvoice.core.l10n

/** What the Watch shows, including states the Phone sends it. One row per text: English, Korean, Japanese, Simplified Chinese. */
internal object L10nWatch {
    val rows: List<L10nRow> = listOf(
        L10nRow("Routing", "라우팅", "ルーティング", "路由"),
        L10nRow("Live", "Live", "Live", "Live"),
    )
}
