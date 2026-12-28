package com.rumi.hermesvoice.core.l10n

/** Every displayed text of both apps. The parts are separate files only for size; a text belongs to one of them. */
object L10nCatalog {
    val rows: List<L10nRow> by lazy { L10nStorage.rows + L10nCore.rows + L10nPhone.rows + L10nWatch.rows + L10nHelp.rows }
}
