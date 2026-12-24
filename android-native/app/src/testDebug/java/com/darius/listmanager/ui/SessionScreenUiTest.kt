package com.darius.listmanager.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTextInput
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.ui.screens.AddProductSheet
import com.darius.listmanager.ui.screens.AddProductSheetContent
import com.darius.listmanager.ui.viewmodel.PickerFeedback
import com.darius.listmanager.ui.viewmodel.PickerProduct
import com.darius.listmanager.ui.viewmodel.PickerSearchState
import com.darius.listmanager.ui.viewmodel.PickerStatus
import com.darius.listmanager.ui.viewmodel.ProductPicker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import com.darius.listmanager.data.local.dao.SessionItemWithProduct
import com.darius.listmanager.data.usecase.DistributorOrderSummary
import com.darius.listmanager.data.usecase.PrePdfSummary
import com.darius.listmanager.ui.components.AppTopBar
import com.darius.listmanager.ui.components.ConfirmSheetContent
import com.darius.listmanager.ui.screens.PdfsReadyContent
import com.darius.listmanager.ui.screens.PrePdfCheckSheetContent
import com.darius.listmanager.ui.screens.SessionContent
import com.darius.listmanager.ui.screens.SessionFooter
import com.darius.listmanager.ui.screens.sessionSubtitle
import com.darius.listmanager.ui.theme.AppTheme
import com.darius.listmanager.ui.viewmodel.SessionUiState
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SessionScreenUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val bread = SessionItemWithProduct(1, 10, 101, "Pâine albă", 1, "Distribuitor A", 2)
    private val milk = SessionItemWithProduct(2, 10, 102, "Lapte 1 L", 1, "Distribuitor A", 1)
    private val flour = SessionItemWithProduct(3, 10, 103, "Făină albă 1 kg", 2, "Distribuitor B", 3)
    private val full = SessionUiState(items = listOf(bread, milk, flour), isLoading = false)

    private val quantities = mutableListOf<Pair<Long, Int>>()
    private val deleted = mutableListOf<Long>()
    private var retries = 0
    private var records = 0
    private var addRequests = 0

    @Before fun turnAnimationsOff() {
        Settings.Global.putFloat(rule.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
    }

    private fun shoot(name: String) {
        rule.waitForIdle()
        runCatching {
            val view = rule.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val dir = File("build/ui-snapshots").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }.onFailure { println("Snapshot skipped: ${it.message}") }
    }

    @Composable
    private fun Screen(state: SessionUiState, dark: Boolean = false, generating: Boolean = false) {
        AppTheme(darkTheme = dark) {
            Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                Column {
                    AppTopBar("Lista curentă", subtitle = sessionSubtitle(state), onBack = {})
                    SessionContent(
                        state = state,
                        onQuantityChange = { item, quantity -> quantities += item.id to quantity },
                        onDelete = { deleted += it.id },
                        onRetry = { retries++ },
                        onRecord = { records++ },
                        onAddProduct = { addRequests++ },
                        modifier = Modifier.weight(1f),
                    )
                    if (state.items.isNotEmpty()) {
                        SessionFooter(generating, onAddProduct = { addRequests++ }) {}
                    }
                }
            }
        }
    }

    @Test fun list_groupsByDistributor_withCounts() {
        rule.setContent { Screen(full) }

        rule.onNodeWithText("Distribuitor A").assertExists()
        rule.onNodeWithText("2 produse").assertExists()
        rule.onNodeWithText("Distribuitor B").assertExists()
        rule.onNodeWithText("1 produs").assertExists()
        rule.onNodeWithText("Personal · 3 produse").assertExists()
        shoot("list-light")
    }

    @Test fun list_darkTheme() {
        rule.setContent { Screen(full, dark = true) }

        rule.onNodeWithText("Pâine albă").assertExists()
        shoot("list-dark")
    }

    @Test fun plusAndMinus_changeTheQuantity() {
        rule.setContent { Screen(full) }

        rule.onNodeWithContentDescription("Crește cantitatea pentru Pâine albă").performClick()
        rule.onNodeWithContentDescription("Scade cantitatea pentru Pâine albă").performClick()

        assertEquals(listOf(1L to 3, 1L to 1), quantities)
    }

    @Test fun minusAtOne_becomesDelete_soSwipingIsntTheOnlyWay() {
        rule.setContent { Screen(full) }

        rule.onNodeWithContentDescription("Scade cantitatea pentru Lapte 1 L").assertDoesNotExist()
        rule.onNodeWithContentDescription("Șterge Lapte 1 L").performClick()

        assertEquals(listOf(2L), deleted)
        assertEquals(emptyList<Pair<Long, Int>>(), quantities)
    }

    @Test fun swipingLeft_deletesTheRow() {
        rule.setContent { Screen(full) }

        rule.onNodeWithText("Făină albă 1 kg").performTouchInput { swipeLeft() }
        rule.waitForIdle()

        assertEquals(listOf(3L), deleted)
    }

    @Test fun loading_showsPlaceholderRows() {
        rule.setContent { Screen(SessionUiState()) }

        rule.onNodeWithContentDescription("Se încarcă").assertExists()
        shoot("list-loading")
    }

    @Test fun loadError_offersRetry() {
        rule.setContent { Screen(SessionUiState(isLoading = false, error = "x")) }

        rule.onNodeWithText("Nu am putut încărca lista").assertExists()
        rule.onNodeWithText("Încearcă din nou").performClick()

        assertEquals(1, retries)
    }

    @Test fun empty_leadsBackToRecording() {
        rule.setContent { Screen(SessionUiState(isLoading = false)) }

        rule.onNodeWithText("Lista e goală").assertExists()
        shoot("list-empty")
        rule.onNodeWithText("Înregistrează").performClick()

        assertEquals(1, records)
    }

    @Test fun empty_offersToAddByTyping() {
        rule.setContent { Screen(SessionUiState(isLoading = false)) }

        rule.onNodeWithText("Adaugă produs").assertHeightIsAtLeast(48.dp).performClick()

        assertEquals(1, addRequests)
    }

    @Test fun empty_darkTheme() {
        rule.setContent { Screen(SessionUiState(isLoading = false), dark = true) }

        rule.onNodeWithText("Adaugă produs").assertExists()
        shoot("list-empty-dark")
    }

    @Test fun empty_largeFont() {
        rule.setContent { LargeFont { Screen(SessionUiState(isLoading = false)) } }

        rule.onNodeWithText("Adaugă produs").assertIsDisplayed()
        rule.onNodeWithText("Înregistrează").assertIsDisplayed()
        shoot("list-empty-large-font")
    }

    @Test fun list_keepsTheAddAction() {
        rule.setContent { Screen(full) }

        rule.onNodeWithText("Adaugă produs").performClick()

        assertEquals(1, addRequests)
    }

    @Test fun list_largeFont() {
        rule.setContent { LargeFont { Screen(full) } }

        rule.onNodeWithText("Adaugă produs").assertIsDisplayed()
        shoot("list-large-font")
    }

    @Test fun generating_cannotAddProductsThePdfWouldMiss() {
        rule.setContent { Screen(full, generating = true) }

        rule.onNodeWithText("Adaugă produs").assertIsNotEnabled()
    }

    @Composable
    private fun LargeFont(content: @Composable () -> Unit) {
        val density = LocalDensity.current.density
        CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f), content = content)
    }

    private val results = PickerSearchState(
        PickerStatus.Results,
        listOf(
            PickerProduct(101, "Pâine albă", "Distribuitor A"),
            PickerProduct(104, "Pâine integrală cu semințe 500 g", "Distribuitor A"),
            PickerProduct(105, "Pesmet de pâine", "Distribuitor B"),
        ),
    )

    private val queries = mutableListOf<String>()
    private val added = mutableListOf<Pair<Long, Int>>()

    @Composable
    private fun Sheet(search: PickerSearchState, dark: Boolean = false, feedback: PickerFeedback? = null) {
        AppTheme(darkTheme = dark) {
            Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
                AddProductSheetContent(
                    search = search,
                    feedback = feedback,
                    quantitiesOnList = mapOf(101L to 2),
                    onQueryChange = { queries += it },
                    onAdd = { product, quantity -> added += product.id to quantity },
                    onClose = {},
                )
            }
        }
    }

    @Test fun sheet_showsProductsWithDistributorAndQuantityOnList() {
        rule.setContent { Sheet(results, feedback = PickerFeedback(1, "Adăugat: Pâine albă × 2")) }
        rule.onNode(hasSetTextAction()).performTextInput("paine")

        rule.onNodeWithText("Pâine albă").assertExists()
        rule.onNodeWithText("Distribuitor B").assertExists()
        rule.onNodeWithText("În listă: 2").assertExists()
        rule.onNodeWithText("Adăugat: Pâine albă × 2").assertIsDisplayed()
        assertEquals("paine", queries.last())
        shoot("add-results-light")
    }

    @Test fun sheet_darkTheme() {
        rule.setContent { Sheet(results, dark = true, feedback = PickerFeedback(1, "Adăugat: Pâine albă × 2")) }
        rule.onNode(hasSetTextAction()).performTextInput("paine")

        rule.onNodeWithText("Pâine albă").assertExists()
        shoot("add-results-dark")
    }

    @Test fun sheet_addsTheChosenQuantity_thenStartsFromOneAgain() {
        rule.setContent { Sheet(results) }

        rule.onNodeWithContentDescription("Scade cantitatea de adăugat").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Crește cantitatea de adăugat")
            .assertTouchHeightIsEqualTo(48.dp)
            .assertTouchWidthIsEqualTo(48.dp)
            .performClick()
            .performClick()
        rule.onNodeWithText("Pâine albă").performClick()
        rule.onNodeWithText("Pesmet de pâine").performClick()

        assertEquals(listOf(101L to 3, 105L to 1), added)
    }

    @Test fun sheet_emptyQuery_saysWhatToType() {
        rule.setContent { Sheet(PickerSearchState(PickerStatus.EmptyQuery)) }

        rule.onNodeWithText("Scrie numele sau un sinonim al produsului.").assertExists()
        shoot("add-empty-query")
    }

    @Test fun sheet_noResults() {
        rule.setContent { Sheet(PickerSearchState(PickerStatus.NoResults)) }

        rule.onNodeWithText("Niciun produs găsit").assertExists()
        shoot("add-no-results")
    }

    @Test fun sheet_emptyCatalog() {
        rule.setContent { Sheet(PickerSearchState(PickerStatus.EmptyCatalog)) }

        rule.onNodeWithText("Catalogul e gol").assertExists()
        shoot("add-empty-catalog")
    }

    @Test fun sheet_largeFont() {
        rule.setContent {
            LargeFont { Sheet(results, feedback = PickerFeedback(1, "Adăugat: Pâine albă × 2")) }
        }

        rule.onNodeWithText("Pâine albă").assertIsDisplayed()
        shoot("add-large-font")
    }

    @Test fun modalSheet_searchesAndAddsSeveralInARow() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val adds = mutableListOf<Triple<Long, Long, Int>>()
        val picker = ProductPicker(
            scope = scope,
            products = flowOf(listOf(ProductEntity(101, "Pâine albă", 1), ProductEntity(102, "Lapte 1 L", 1))),
            distributors = flowOf(listOf(DistributorEntity(1, "Distribuitor A"))),
            sessionId = { 10L },
            addToList = { session, product, quantity -> adds += Triple(session, product, quantity) },
        )
        rule.setContent { AppTheme(darkTheme = false) { AddProductSheet(picker, emptyMap(), onDismiss = {}) } }

        rule.onNode(hasSetTextAction()).assertIsFocused().performTextInput("paine")
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Pâine albă").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Pâine albă").performClick()
        rule.onNodeWithText("Pâine albă").performClick()

        assertEquals(listOf(Triple(10L, 101L, 1), Triple(10L, 101L, 1)), adds)
        rule.onNodeWithText("Adăugat: Pâine albă × 1").assertExists()
        scope.cancel()
    }

    @Test fun generating_cannotBeStartedTwice() {
        rule.setContent { Screen(full, generating = true) }

        rule.onNodeWithText("Se generează…").assertIsNotEnabled()
    }

    @Test fun clearConfirmation_namesWhatHappens() {
        var cleared = 0
        rule.setContent {
            AppTheme(darkTheme = false) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    ConfirmSheetContent(
                        title = "Golești lista?",
                        message = "Toate produsele vor fi șterse din lista curentă.",
                        confirmLabel = "Golește lista",
                        onConfirm = { cleared++ },
                        onDismiss = {},
                    )
                }
            }
        }

        shoot("list-clear-sheet")
        rule.onNodeWithText("Golește lista").performClick()

        assertEquals(1, cleared)
    }

    @Test fun pdfsReady_canShareAgain_orFinish() {
        var shares = 0
        var dones = 0
        rule.setContent {
            AppTheme(darkTheme = false) { PdfsReadyContent(2, { shares++ }, { dones++ }) }
        }

        rule.onNodeWithText("PDF-urile sunt gata").assertExists()
        shoot("list-pdfs-ready")
        rule.onNodeWithText("Distribuie").performClick()
        rule.onNodeWithText("Gata").performClick()

        assertEquals(1, shares)
        assertEquals(1, dones)
    }

    @Test fun prePdfCheck_showsDistributorTotalsAndWarnings_beforeConfirming() {
        var confirmed = 0
        var resynced = 0
        var dismissed = 0
        val summary = PrePdfSummary(
            sessionId = 10L,
            distributors = listOf(
                DistributorOrderSummary("Distribuitor A", 2, 3),
                DistributorOrderSummary("Distribuitor B", 1, 3),
            ),
            totalItems = 3,
            totalQuantity = 6,
            needsReviewCount = 2,
            unknownCount = 1,
            pendingOpsCount = 1,
            heldConflictsCount = 0,
            syncWarning = "Ești offline — pot lipsi modificări făcute de colegi pe server.",
        )

        rule.setContent {
            AppTheme(darkTheme = false) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    PrePdfCheckSheetContent(
                        summary = summary,
                        onConfirm = { confirmed++ },
                        onResync = { resynced++ },
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }

        rule.onNodeWithText("Verificare înainte de PDF").assertExists()
        rule.onNodeWithText("Distribuitor A").assertExists()
        rule.onNodeWithText("2 produse · 3 buc.").assertExists()
        rule.onNodeWithText("Ai 2 produse în «De rezolvat» — nu vor apărea pe PDF.").assertExists()
        rule.onNodeWithText("Ai 1 produs necunoscut — nu va apărea pe PDF.").assertExists()
        shoot("pre-pdf-warnings")
        rule.onNodeWithText("Reîncearcă").performClick()
        rule.onNodeWithText("Generează oricum").performClick()
        rule.onNodeWithText("Înapoi").performClick()

        assertEquals(1, resynced)
        assertEquals(1, confirmed)
        assertEquals(1, dismissed)
    }

    @Test fun prePdfCheck_withNothingOpen_endsTheListWithoutWarnings() {
        val summary = PrePdfSummary(
            sessionId = 10L,
            distributors = listOf(
                DistributorOrderSummary("Distribuitor A", 2, 3),
                DistributorOrderSummary("Distribuitor B", 1, 3),
            ),
            totalItems = 3,
            totalQuantity = 6,
            needsReviewCount = 0,
            unknownCount = 0,
            pendingOpsCount = 0,
            heldConflictsCount = 0,
        )
        rule.setContent {
            AppTheme(darkTheme = true) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    PrePdfCheckSheetContent(summary, onConfirm = {}, onResync = {}, onDismiss = {})
                }
            }
        }

        rule.onNodeWithText("Generează și încheie lista").assertExists()
        rule.onNodeWithText("Generează oricum").assertDoesNotExist()
        shoot("pre-pdf-clean-dark")
    }
}
