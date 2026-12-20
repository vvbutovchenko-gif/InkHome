package app.inkhome.feature.home

import android.content.Context

internal class HomePreferences(context: Context) {
    private val store = context.getSharedPreferences("home", Context.MODE_PRIVATE)

    fun read() = HomeOptions.decode(store.all)

    fun save(options: HomeOptions) {
        val editor = store.edit()
        options.encode().forEach { (key, value) -> editor.putString(key, value) }
        editor.apply()
    }
}
