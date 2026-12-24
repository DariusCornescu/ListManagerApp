package com.darius.listmanager.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.darius.listmanager.ui.components.AppEmptyState
import com.darius.listmanager.ui.components.AppIconButton
import com.darius.listmanager.ui.components.AppTextField
import com.darius.listmanager.ui.components.BannerTone
import com.darius.listmanager.ui.components.SheetBody
import com.darius.listmanager.ui.components.SkeletonRows
import com.darius.listmanager.ui.components.StatusBanner
import com.darius.listmanager.ui.components.rememberHaptics
import com.darius.listmanager.ui.viewmodel.PICKER_MAX_QUANTITY
import com.darius.listmanager.ui.viewmodel.PickerFeedback
import com.darius.listmanager.ui.viewmodel.PickerProduct
import com.darius.listmanager.ui.viewmodel.PickerSearchState
import com.darius.listmanager.ui.viewmodel.PickerStatus
import com.darius.listmanager.ui.viewmodel.ProductPicker
import kotlinx.coroutines.delay

private const val FEEDBACK_MILLIS = 4_000L

/** Adds catalog products by typing. It stays open, so several can be added in a row. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AddProductSheet(
    picker: ProductPicker,
    quantitiesOnList: Map<Long, Int>,
    onDismiss: () -> Unit,
) {
    val search by picker.search.collectAsState()
    val feedback by picker.feedback.collectAsState()
    val close = {
        picker.clearFeedback()
        onDismiss()
    }

    LaunchedEffect(feedback?.id) {
        if (feedback != null) {
            delay(FEEDBACK_MILLIS)
            picker.clearFeedback()
        }
    }

    ModalBottomSheet(
        onDismissRequest = close,
        // Open fully, so the keyboard doesn't cover the results.
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        AddProductSheetContent(
            search = search,
            feedback = feedback,
            quantitiesOnList = quantitiesOnList,
            onQueryChange = picker::setQuery,
            onAdd = picker::add,
            onClose = close,
            modifier = Modifier
                .fillMaxHeight(0.92f)
                .imePadding(),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AddProductSheetContent(
    search: PickerSearchState,
    feedback: PickerFeedback?,
    quantitiesOnList: Map<Long, Int>,
    onQueryChange: (String) -> Unit,
    onAdd: (PickerProduct, Int) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var quantity by rememberSaveable { mutableIntStateOf(1) }
    val haptic = rememberHaptics()

    LaunchedEffect(query) { onQueryChange(query) }

    SheetBody(modifier) {
        Box(Modifier.weight(1f, fill = false)) {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                // Room to scroll the last result above the confirmation.
                contentPadding = PaddingValues(bottom = 72.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "title") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Adaugă produs",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.ExtraBold,
                            modifier = Modifier.weight(1f),
                        )
                        AppIconButton(Icons.Rounded.Close, "Închide", onClose)
                    }
                }
                stickyHeader(key = "controls") {
                    SearchControls(
                        query = query,
                        onQueryChange = { query = it },
                        quantity = quantity,
                        onQuantityChange = { quantity = it },
                    )
                }
                when (search.status) {
                    PickerStatus.Loading -> item(key = "loading") { SkeletonRows(count = 3) }
                    PickerStatus.EmptyCatalog -> item(key = "empty-catalog") {
                        AppEmptyState(
                            icon = Icons.Rounded.Inventory2,
                            title = "Catalogul e gol",
                            message = "Produsele apar aici după ce se descarcă de pe server.",
                        )
                    }
                    PickerStatus.EmptyQuery -> item(key = "empty-query") {
                        Text(
                            "Scrie numele sau un sinonim al produsului.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                        )
                    }
                    PickerStatus.NoResults -> item(key = "no-results") {
                        AppEmptyState(
                            icon = Icons.Rounded.SearchOff,
                            title = "Niciun produs găsit",
                            message = "Încearcă alt nume sau doar o parte din el.",
                        )
                    }
                    PickerStatus.Results -> items(search.products, key = { it.id }) { product ->
                        ProductResultRow(
                            product = product,
                            onList = quantitiesOnList[product.id],
                            onClick = {
                                haptic()
                                onAdd(product, quantity)
                                // The next product starts from one again.
                                quantity = 1
                            },
                        )
                    }
                }
            }
            if (feedback != null) {
                StatusBanner(
                    text = feedback.text,
                    tone = if (feedback.isError) BannerTone.Error else BannerTone.Success,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }
}

@Composable
private fun SearchControls(
    query: String,
    onQueryChange: (String) -> Unit,
    quantity: Int,
    onQuantityChange: (Int) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current

    LaunchedEffect(Unit) { focus.requestFocus() }

    // Opaque, because results scroll underneath.
    Column(Modifier.background(scheme.surface)) {
        AppTextField(
            value = query,
            onValueChange = onQueryChange,
            label = "Caută produs",
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
            modifier = Modifier.focusRequester(focus),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
        ) {
            Text(
                "Cantitate",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 2.dp),
            )
            AppIconButton(
                Icons.Rounded.Remove,
                "Scade cantitatea de adăugat",
                { onQuantityChange(quantity - 1) },
                enabled = quantity > 1,
            )
            Text(
                "$quantity",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(min = 32.dp),
            )
            AppIconButton(
                Icons.Rounded.Add,
                "Crește cantitatea de adăugat",
                { onQuantityChange(quantity + 1) },
                enabled = quantity < PICKER_MAX_QUANTITY,
            )
        }
    }
}

@Composable
private fun ProductResultRow(product: PickerProduct, onList: Int?, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(scheme.surfaceVariant)
            .clickable(onClickLabel = "Adaugă în listă", role = Role.Button, onClick = onClick)
            .heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(product.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(
                product.distributorName,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
            if (onList != null) {
                Text(
                    "În listă: $onList",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        // The row is the button, and its click label says what a tap does.
        Icon(Icons.Rounded.Add, contentDescription = null, tint = scheme.onSurface)
    }
}
