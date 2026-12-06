package app.orchard.tv.system

/**
 * 把源站地址塞进本地代理地址的查询串里：URL-safe Base64，无换行。
 *
 * ConfigServer 和 HlsArbiter 都要用（一个生成入口地址，一个生成播放列表里的分片和密钥地址），
 * 放一份避免两边各写一遍编码参数——NO_WRAP 漏一个，长地址就会被 76 字符的换行截断。
 */
internal object Args {
    fun encode(value: String): String = android.util.Base64.encodeToString(
        value.toByteArray(Charsets.UTF_8),
        android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP,
    )

    fun decode(arg: String): String? = runCatching {
        String(
            android.util.Base64.decode(arg, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING),
            Charsets.UTF_8,
        )
    }.getOrNull()
}
