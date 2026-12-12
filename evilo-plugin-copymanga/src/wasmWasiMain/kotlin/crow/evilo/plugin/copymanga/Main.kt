package crow.evilo.plugin.copymanga

import crow.evilo.plugin.api.EviloHostService
import crow.evilo.plugin.api.EviloPluginService
import crow.evilo.plugin.build.releaseDescriptor
import crow.wasmline.Wasmline
import crow.wasmline.bind
import crow.wasmline.link

fun main() {
    val runtime = Wasmline.get()
    runtime.bind(EviloPluginService::class, CopyMangaPlugin(releaseDescriptor) { runtime.link<EviloHostService>() })
}
