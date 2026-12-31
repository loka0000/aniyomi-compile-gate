package eu.kanade.tachiyomi.ui.cloudstream

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.cloudstream.CloudStreamContent
import eu.kanade.presentation.util.Screen

/** The CloudStream repositories screen, reachable from More. */
class CloudStreamScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel { CloudStreamScreenModel() }
        val state by screenModel.state.collectAsState()

        CloudStreamContent(
            state = state,
            onBack = { navigator.pop() },
            onEnabledChange = screenModel::setEnabled,
            onLinkChange = screenModel::setLink,
            onAddRepository = screenModel::addRepository,
            onRemoveRepository = screenModel::removeRepository,
            onRetryRepository = screenModel::retryRepository,
            onInstall = screenModel::install,
            onRemovePlugin = screenModel::removePlugin,
            onMessageShown = screenModel::dismissMessage,
        )
    }
}
