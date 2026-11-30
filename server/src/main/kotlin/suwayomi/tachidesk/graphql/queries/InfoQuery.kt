package suwayomi.tachidesk.graphql.queries

import android.app.Application
import android.content.Context
import com.expediagroup.graphql.generator.annotations.GraphQLDeprecated
import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import suwayomi.tachidesk.global.impl.AppUpdate
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.AboutWebUI
import suwayomi.tachidesk.graphql.types.PlatformInfo
import suwayomi.tachidesk.graphql.types.WebUIFlavor
import suwayomi.tachidesk.graphql.types.WebUIUpdateCheck
import suwayomi.tachidesk.graphql.types.WebUIUpdateStatus
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.generated.BuildConfig
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.server.util.Platform
import suwayomi.tachidesk.server.util.WebInterfaceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.UUID
import java.util.concurrent.CompletableFuture

class InfoQuery {
    companion object {
        private const val INSTANCE_ID_KEY = "instanceId"

        private val instanceId: String by lazy {
            val preferences = Injekt.get<Application>().getSharedPreferences("server_util", Context.MODE_PRIVATE)
            preferences.getString(INSTANCE_ID_KEY, null)
                ?: UUID.randomUUID().toString().also { preferences.edit().putString(INSTANCE_ID_KEY, it).apply() }
        }
    }

    data class AboutServerPayload(
        @GraphQLDescription("Random id generated on first use, stable for as long as the server's data exists")
        val instanceId: String,
        val name: String,
        val version: String,
        @GraphQLDeprecated("The version includes the revision as the patch number")
        val revision: String,
        val buildType: String,
        val buildTime: Long,
        val github: String,
        val discord: String,
        val platformInfo: PlatformInfo,
    )

    fun aboutServer(): AboutServerPayload =
        AboutServerPayload(
            instanceId,
            BuildConfig.NAME,
            BuildConfig.VERSION,
            BuildConfig.REVISION,
            BuildConfig.BUILD_TYPE,
            BuildConfig.BUILD_TIME,
            BuildConfig.GITHUB,
            BuildConfig.DISCORD,
            PlatformInfo(Platform.current),
        )

    data class CheckForServerUpdatesPayload(
        /** [channel] mirrors [suwayomi.tachidesk.server.BuildConfig.BUILD_TYPE] */
        val channel: String,
        val tag: String,
        val url: String,
    )

    @RequireAuth
    fun checkForServerUpdates(): CompletableFuture<List<CheckForServerUpdatesPayload>> =
        future {
            AppUpdate.checkUpdate().map {
                CheckForServerUpdatesPayload(
                    channel = it.channel,
                    tag = it.tag,
                    url = it.url,
                )
            }
        }

    @RequireAuth
    fun aboutWebUI(): CompletableFuture<AboutWebUI> =
        future {
            WebInterfaceManager.getAboutInfo()
        }

    @RequireAuth
    fun checkForWebUIUpdate(): CompletableFuture<WebUIUpdateCheck> =
        future {
            val (version, updateAvailable) = WebInterfaceManager.isUpdateAvailable(WebUIFlavor.current, raiseError = true)
            WebUIUpdateCheck(
                channel = serverConfig.webUIChannel.value,
                tag = version,
                updateAvailable,
            )
        }

    @RequireAuth
    fun getWebUIUpdateStatus(): WebUIUpdateStatus = WebInterfaceManager.status.value
}
