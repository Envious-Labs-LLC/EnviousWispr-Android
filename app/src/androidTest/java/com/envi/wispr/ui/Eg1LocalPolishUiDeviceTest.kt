package com.envi.wispr.ui

import android.content.Context
import android.net.NetworkCapabilities
import androidx.activity.ComponentActivity
import com.envi.wispr.ui.theme.EnviousWisprTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyChild
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkManager
import com.envi.wispr.models.ModelDeliveryControlStore
import com.envi.wispr.models.ModelDeliveryWorker
import com.envi.wispr.models.ModelHealth
import com.envi.wispr.models.ModelManifest
import com.envi.wispr.models.ModelStorage
import com.envi.wispr.models.ModelUiAction
import com.envi.wispr.models.ModelUiState
import com.envi.wispr.polish.LocalPolishModel
import com.envi.wispr.providers.PolishMode
import com.envi.wispr.providers.ui.ProviderDiscoveryUiState
import com.envi.wispr.providers.ui.ProviderSettingsUiState
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome: browsing an uninstalled model leaves the installed model active and makes download reachable.
 */
@RunWith(AndroidJUnit4::class)
class Eg1LocalPolishUiDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val isTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    private fun modelTile(label: String) = hasText(label) and isTab

    @Test
    fun browsingEg1MicroKeepsS1ActiveAndOffersDownload() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val s1State = ModelUiState("Ready", ModelHealth.READY, action = ModelUiAction.REMOVE)
        val eg1State = ModelUiState("Missing", ModelHealth.NOT_READY, action = ModelUiAction.DOWNLOAD)
        var nextSequence = 0
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.OFFLINE_S1,
                localPolishModel = LocalPolishModel.S1_MINI,
            ),
        )

        compose.setContent {
            EnviousWisprTheme {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = s1State,
                    eg1State = eg1State,
                    discovery = ProviderDiscoveryUiState(),
                    onSetMode = { mode ->
                        nextSequence += 1
                        settingsState.value = settingsState.value.copy(mode = mode, writeSequence = nextSequence)
                        nextSequence
                    },
                    onSetLocalModel = { picked ->
                        nextSequence += 1
                        settingsState.value = settingsState.value.copy(localPolishModel = picked, writeSequence = nextSequence)
                        nextSequence
                    },
                    onSetS1Control = { control ->
                        nextSequence += 1
                        settingsState.value = settingsState.value.copy(s1Control = control, writeSequence = nextSequence)
                        nextSequence
                    },
                    onSave = { _, _, _, _ -> 0 },
                    onClearProvider = { 0 },
                    onCheckKey = { _, _ -> 0 },
                    onKeyDraftChanged = {},
                    onLoadCachedModels = {},
                    onRefreshReadiness = {},
                )
            }
        }

        val s1Tile = compose.onNode(modelTile("S1-mini")).performScrollTo()
        val eg1Tile = compose.onNode(modelTile("EG-1 Micro")).performScrollTo()
        s1Tile.assertIsSelected()
        eg1Tile.assertIsNotSelected()
        val s1Height = with(compose.density) { s1Tile.fetchSemanticsNode().boundsInRoot.height.toDp() }
        val eg1Height = with(compose.density) { eg1Tile.fetchSemanticsNode().boundsInRoot.height.toDp() }
        assertTrue("Expected S1-mini tile touch target >= 48.dp, got $s1Height", s1Height >= 48.dp)
        assertTrue("Expected EG-1 Micro tile touch target >= 48.dp, got $eg1Height", eg1Height >= 48.dp)

        compose.onNodeWithText("484.2 MB on this phone").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Casual").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Semi-casual").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Semi-formal").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Formal").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Prose").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Lists").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("General").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Email").performScrollTo().assertIsDisplayed()
        // One in Context, one in Processing.
        compose.onAllNodesWithText("Automatic").assertCountEquals(2)
        compose.onNodeWithText("Change").assertDoesNotExist()
        compose.onNodeWithText(LocalPolishBenchmarkFacts.CARD_TITLE).assertDoesNotExist()

        eg1Tile.performScrollTo().performClick()

        compose.onNode(modelTile("EG-1 Micro")).assertIsSelected()
        compose.onNode(modelTile("S1-mini") and hasText("Active")).assertIsNotSelected()
        compose.onNodeWithText("Casual").assertDoesNotExist()
        compose.onNodeWithText(LocalPolishBenchmarkFacts.CARD_TITLE).assertDoesNotExist()
        // #531: model files (607.4 MB) plus the engine cache MNN builds (weights 700.0 MB, saved prompts, scratch).
        compose.onNodeWithText("1.4 GB on this phone").assertIsDisplayed()
        compose.onNodeWithText("Envious Labs").assertIsDisplayed()
        compose.onNodeWithText("Not downloaded").assertIsDisplayed()

        val workName = ModelDeliveryWorker.downloadWorkName(ModelManifest.eg1Micro)
        val workManager = WorkManager.getInstance(context)
        workManager.cancelUniqueWork(workName).result.get(10, TimeUnit.SECONDS)
        val beforeIds = workManager.getWorkInfosForUniqueWork(workName).get(10, TimeUnit.SECONDS).map { it.id }.toSet()
        try {
            val downloadButton = compose.onNodeWithText("Download").performScrollTo()
            downloadButton.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            downloadButton.performClick()
            compose.waitUntil("EG-1 Micro Download click did not enqueue a new work item for $workName", 5_000L) {
                workManager.getWorkInfosForUniqueWork(workName).get(10, TimeUnit.SECONDS).any { it.id !in beforeIds }
            }
            val queued = workManager.getWorkInfosForUniqueWork(workName).get(10, TimeUnit.SECONDS)
                .single { it.id !in beforeIds }
            val request = checkNotNull(queued.constraints.requiredNetworkRequest)
            assertTrue("Wi-Fi remains required", request.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            assertTrue("Wi-Fi via a VPN is eligible", !request.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
            assertTrue("Wi-Fi-only waits for validated Wi-Fi", request.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        } finally {
            workManager.cancelUniqueWork(workName).result.get(10, TimeUnit.SECONDS)
            ModelDeliveryControlStore(ModelStorage.root(context)).clear(ModelManifest.eg1Micro)
        }
    }

    @Test
    fun aWorkingPreviousRevisionKeepsUninstallAlongsideTheUpdate() {
        val model = ModelManifest.eg1Micro
        val pending = com.envi.wispr.models.modelUiState(false, "SUCCEEDED", staleInstalled = true)
        val state = pending.withInstalledPolish(model, model.previous.single(), null)
        assertTrue(state.health == ModelHealth.READY)
        assertTrue(pending.withInstalledPolish(model, null, null).health != ModelHealth.READY)
        compose.setContent {
            EnviousWisprTheme {
                androidx.compose.foundation.layout.Column {
                    LocalPolishDeliveryActions(LocalPolishModel.EG1_MICRO, state, true, null) {}
                }
            }
        }
        compose.onNodeWithText("Update available").assertIsDisplayed()
        compose.onNodeWithText("Update").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Uninstall").assertIsDisplayed().performClick()
        compose.onNodeWithText("Uninstall EG-1 Micro?").assertIsDisplayed()
        compose.onNodeWithText("Keep model").performClick()
        compose.onNodeWithText("Update").assertIsDisplayed()
    }

    @Test
    fun installedEg1MicroShowsMeasuredHeadToHeadBenchmarkRows() {
        val readyState = ModelUiState("Ready", ModelHealth.READY, action = ModelUiAction.REMOVE)
        val settingsState = mutableStateOf(
            ProviderSettingsUiState(
                loading = false,
                mode = PolishMode.OFFLINE_S1,
                localPolishModel = LocalPolishModel.EG1_MICRO,
            ),
        )

        compose.setContent {
            EnviousWisprTheme {
                PolishScreen(
                    settings = settingsState.value,
                    s1State = readyState,
                    eg1State = readyState,
                    discovery = ProviderDiscoveryUiState(),
                    onSetMode = { 0 },
                    onSetLocalModel = { 0 },
                    onSetS1Control = { 0 },
                    onSave = { _, _, _, _ -> 0 },
                    onClearProvider = { 0 },
                    onCheckKey = { _, _ -> 0 },
                    onKeyDraftChanged = {},
                    onLoadCachedModels = {},
                    onRefreshReadiness = {},
                )
            }
        }

        compose.onNodeWithText(LocalPolishBenchmarkFacts.CARD_TITLE).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(LocalPolishBenchmarkFacts.METHODOLOGY_BODY).assertDoesNotExist()
        compose.onNodeWithText("TBD").assertDoesNotExist()

        val s1Header = compose.onNode(hasText("S1-mini") and hasAnySibling(hasText("EG-1 Micro 1.0")) and !isTab)
            .performScrollTo()
            .assertIsDisplayed()
        val eg1Header = compose.onNode(hasText("EG-1 Micro 1.0") and hasAnySibling(hasText("S1-mini")) and !isTab)
            .performScrollTo()
            .assertIsDisplayed()
        val s1HeaderCenterX = s1Header.fetchSemanticsNode().boundsInRoot.center.x
        val eg1HeaderCenterX = eg1Header.fetchSemanticsNode().boundsInRoot.center.x
        assertTrue("Columns should appear left-to-right", s1HeaderCenterX < eg1HeaderCenterX)

        for (row in LocalPolishBenchmarkFacts.rows) {
            val measureNode = compose.onNodeWithText(row.measure).performScrollTo().assertIsDisplayed()
            val s1Node = compose.onNode(hasText(row.s1Mini) and hasAnyAncestor(hasAnyChild(hasText(row.measure))))
                .performScrollTo()
                .assertIsDisplayed()
            val eg1Node = compose.onNode(hasText(row.eg1Micro) and hasAnyAncestor(hasAnyChild(hasText(row.measure))))
                .performScrollTo()
                .assertIsDisplayed()
            val measureBounds = measureNode.fetchSemanticsNode().boundsInRoot
            val s1Bounds = s1Node.fetchSemanticsNode().boundsInRoot
            val eg1Bounds = eg1Node.fetchSemanticsNode().boundsInRoot
            assertTrue("S1-mini value ${row.s1Mini} should align vertically with ${row.measure}", abs(s1Bounds.center.y - measureBounds.center.y) < 20f)
            assertTrue("EG-1 Micro value ${row.eg1Micro} should align vertically with ${row.measure}", abs(eg1Bounds.center.y - measureBounds.center.y) < 20f)
            assertTrue("S1-mini value ${row.s1Mini} should center under S1-mini column", abs(s1Bounds.center.x - s1HeaderCenterX) < 12f)
            assertTrue("EG-1 Micro value ${row.eg1Micro} should center under EG-1 Micro column", abs(eg1Bounds.center.x - eg1HeaderCenterX) < 12f)
        }

        compose.onNodeWithContentDescription(LocalPolishBenchmarkFacts.METHODOLOGY_BUTTON_DESCRIPTION)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithText(LocalPolishBenchmarkFacts.METHODOLOGY_TITLE).assertIsDisplayed()
        compose.onNodeWithText(LocalPolishBenchmarkFacts.METHODOLOGY_BODY).assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()
        compose.onNodeWithText(LocalPolishBenchmarkFacts.METHODOLOGY_BODY).assertDoesNotExist()
    }
}
