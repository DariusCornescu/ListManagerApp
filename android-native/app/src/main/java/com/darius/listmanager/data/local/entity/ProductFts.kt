package com.darius.listmanager.data.local.entity

import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions

// unicode61 folds case and diacritics, in the index and in the query alike. Spoken text
// reaches the search without diacritics, while stored names keep them.
@Fts4(contentEntity = ProductEntity::class, tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "products_fts")
data class ProductFts(
    val name: String,
    val aliases : String
)
