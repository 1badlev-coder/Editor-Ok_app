package site.kentok.lists.util

/** Мост «WebView → системное окно сохранения файла». Регистрируется в MainActivity. */
object FileSaveHub {
    @Volatile
    var handler: ((name: String, mime: String, bytes: ByteArray) -> Unit)? = null
}
