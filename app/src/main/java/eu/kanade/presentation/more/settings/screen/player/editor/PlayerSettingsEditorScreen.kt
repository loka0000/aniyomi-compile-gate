package eu.kanade.presentation.more.settings.screen.player.editor

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.more.settings.screen.player.MpvOnlyContent
import eu.kanade.presentation.more.settings.screen.player.editor.codeeditor.CodeEditScreen
import eu.kanade.presentation.more.settings.screen.player.editor.components.EditorScreen
import eu.kanade.presentation.more.settings.screen.player.editor.components.FileCreateDialog
import eu.kanade.presentation.more.settings.screen.player.editor.components.FileDeleteDialog
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import tachiyomi.presentation.core.util.collectAsState as preferenceCollectAsState

object PlayerSettingsEditorScreen : Screen() {

    @Composable
    override fun Content() {
        // The editor writes the same libmpv files. On Media3 it says so rather than opening a pane of
        // controls that change nothing.
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        // Read the way the settings list reads it: a trip to the player and back re-filters that list
        // while this pane stays open, and a value read once would leave the pane explaining a screen
        // the list no longer offers. The alias keeps the app's own collectAsState for preferences
        // apart from the runtime one this file already uses for the screen model's state.
        val engine by remember { Injekt.get<PlayerPreferences>() }.playerEngine().preferenceCollectAsState()
        if (engine == PlayerEngineType.MEDIA3) {
            MpvOnlyContent(AYMR.strings.pref_player_editor, navigateUp = { navigator.pop() })
            return
        }
        val screenModel = rememberScreenModel { PlayerSettingsEditorScreenModel(context) }

        val state by screenModel.state.collectAsState()
        val dialog by screenModel.dialogShown.collectAsState()
        val selectedType by screenModel.selectedType.collectAsState()

        // Every return to this screen re-reads the list: the editor has just written a file, and the
        // size and date on the row are the reason he is looking.
        LaunchedEffect(Unit) { screenModel.refresh() }

        when (dialog) {
            null -> {}
            EditorFileDialog.Create -> {
                FileCreateDialog(
                    initialName = null,
                    fileExtension = selectedType.fileExtension,
                    onDismissRequest = screenModel::dismissDialog,
                    isValid = screenModel::isValidName,
                    onConfirm = screenModel::createFile,
                )
            }
            is EditorFileDialog.Edit -> {
                val name = (dialog as EditorFileDialog.Edit).item.name
                FileCreateDialog(
                    initialName = name,
                    fileExtension = selectedType.fileExtension,
                    onDismissRequest = screenModel::dismissDialog,
                    isValid = screenModel::isValidName,
                    onConfirm = { screenModel.editFile(name, it) },
                )
            }
            is EditorFileDialog.Delete -> {
                val name = (dialog as EditorFileDialog.Delete).item.name
                FileDeleteDialog(
                    name = name,
                    onDismissRequest = screenModel::dismissDialog,
                    onDelete = { screenModel.deleteFile(name) },
                )
            }
        }

        EditorScreen(
            state = state,
            selectedType = selectedType,
            onSelectType = screenModel::onSelectType,
            onClickItem = {
                screenModel.getFilePath(it.name).let { filePath ->
                    navigator.push(CodeEditScreen(filePath))
                }
            },
            onRenameItem = { screenModel.showDialog(EditorFileDialog.Edit(it)) },
            onDeleteItem = { screenModel.showDialog(EditorFileDialog.Delete(it)) },
            onClickAdd = { screenModel.showDialog(EditorFileDialog.Create) },
            navigateUp = navigator::pop,
        )
    }
}
