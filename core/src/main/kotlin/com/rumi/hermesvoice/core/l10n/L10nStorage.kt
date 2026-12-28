package com.rumi.hermesvoice.core.l10n

/** The saved-chats page of the Phone and its two deletes. One row per text: English, Korean, Japanese, Simplified Chinese. */
internal object L10nStorage {
    val rows: List<L10nRow> = listOf(
        L10nRow("Manage saved chats", "저장된 대화 관리", "保存した会話の管理", "管理已保存的对话"),
        L10nRow("Phone", "휴대폰", "スマートフォン", "手机"),
        L10nRow("Watch", "워치", "ウォッチ", "手表"),
        L10nRow("Conversations", "대화", "会話", "对话"),
        L10nRow("Received messages stay on each device until you delete them.", "받은 메시지는 직접 삭제할 때까지 각 기기에 남습니다.", "受信したメッセージは、削除するまで各デバイスに残ります。", "收到的消息会一直保留在各设备上，直到你将其删除。"),
        L10nRow("Live session data is kept.", "Live 세션 데이터는 그대로 유지됩니다.", "Liveセッションのデータは残ります。", "Live 会话数据会保留。"),
        L10nRow("Delete chat messages?", "채팅 메시지를 삭제할까요?", "チャットメッセージを削除しますか？", "要删除聊天消息吗？"),
        L10nRow("Only non-Live chat messages stored on this phone are deleted.", "이 휴대폰에 저장된 메시지 중 Live가 아닌 채팅 메시지만 삭제합니다.", "このスマートフォンに保存された、Live以外のチャットメッセージだけを削除します。", "仅删除保存在此手机上的非 Live 聊天消息。"),
        L10nRow("Live sessions and transcripts are kept.", "Live 세션과 전사는 유지됩니다.", "Liveセッションと文字起こしは残ります。", "Live 会话和转写内容会保留。"),
        L10nRow("Server conversations and sign-in settings are unchanged.", "서버의 대화와 로그인 설정은 바뀌지 않습니다.", "サーバー上の会話とサインイン設定は変わりません。", "服务器上的对话和登录设置不变。"),
        L10nRow("Messages are saved again when received or reopened.", "메시지를 새로 받거나 대화를 다시 열면 다시 저장됩니다.", "メッセージを受信したり、会話を開き直したりすると、再び保存されます。", "收到新消息或重新打开对话时，消息会再次保存。"),
        L10nRow("Delete the watch's saved chats?", "워치에 저장된 대화를 삭제할까요?", "ウォッチに保存された会話を削除しますか？", "要删除手表上保存的对话吗？"),
        L10nRow("Only non-Live chat messages stored on the watch are deleted.", "워치에 저장된 메시지 중 Live가 아닌 채팅 메시지만 삭제합니다.", "ウォッチに保存された、Live以外のチャットメッセージだけを削除します。", "仅删除保存在手表上的非 Live 聊天消息。"),
        L10nRow("Phone and server chats stay.", "휴대폰과 서버의 대화는 그대로 유지됩니다.", "スマートフォンとサーバーの会話は残ります。", "手机和服务器上的对话会保留。"),
        L10nRow("Delete", "삭제", "削除", "删除"),
        L10nRow("Deleting…", "삭제 중…", "削除中…", "正在删除…"),
        L10nRow("Chat messages stored on this phone were deleted.", "이 휴대폰에 저장된 채팅 메시지를 삭제했습니다.", "このスマートフォンに保存されたチャットメッセージを削除しました。", "已删除保存在此手机上的聊天消息。"),
        L10nRow("Couldn't delete the stored chat messages. Check device storage and try again.", "저장된 채팅 메시지를 삭제하지 못했습니다. 기기 저장 공간을 확인하고 다시 시도하세요.", "保存されたチャットメッセージを削除できませんでした。デバイスのストレージを確認して、もう一度お試しください。", "无法删除已保存的聊天消息。请检查设备存储空间后重试。"),
        L10nRow("Chat messages stored on the watch were deleted.", "워치에 저장된 채팅 메시지를 삭제했습니다.", "ウォッチに保存されたチャットメッセージを削除しました。", "已删除保存在手表上的聊天消息。"),
        L10nRow("The watch couldn't delete its saved chats. Try again.", "워치에서 저장된 대화를 삭제하지 못했습니다. 다시 시도하세요.", "ウォッチで保存された会話を削除できませんでした。もう一度お試しください。", "手表无法删除已保存的对话。请重试。"),
        L10nRow("Watch app not reachable. Nothing was deleted.", "워치 앱에 연결할 수 없습니다. 삭제된 대화는 없습니다.", "ウォッチアプリに接続できません。何も削除されていません。", "无法连接手表应用。未删除任何内容。"),
        L10nRow("The watch didn't confirm the delete. Check the connection and try again.", "워치에서 삭제 완료 응답을 받지 못했습니다. 연결을 확인하고 다시 시도하세요.", "ウォッチから削除完了の応答がありませんでした。接続を確認して、もう一度お試しください。", "未收到手表的删除确认。请检查连接后重试。"),
        L10nRow("Couldn't save on this watch.", "이 워치에 저장하지 못했습니다.", "このウォッチに保存できませんでした。", "无法保存到此手表。"),
    )
}
