package com.rumi.hermesvoice.core.l10n

/** The saved-chats page of the Phone and its two deletes. One row per text: English, Korean, Japanese, Simplified Chinese. */
internal object L10nStorage {
    val rows: List<L10nRow> = listOf(
        L10nRow("Manage saved chats", "저장된 대화 관리", "保存したチャットの管理", "管理已保存的对话"),
        L10nRow("Phone", "휴대폰", "スマートフォン", "手机"),
        L10nRow("Watch", "워치", "ウォッチ", "手表"),
    )
}
