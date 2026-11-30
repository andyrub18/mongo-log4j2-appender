package io.github.andyrub18.helpers

import com.mongodb.MongoCommandException
import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.Indexes
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import kotlinx.coroutines.flow.toList
import org.bson.BsonDocument

// The server's error code for creating a collection that already exists
private const val NAMESPACE_EXISTS = 48

/**
 * Creates the collection unless it already exists. One command, where listing every collection name first
 * would cost more with each collection the database holds.
 */
internal suspend fun MongoDatabase.createCollectionIfMissing(collectionName: String) {
    try {
        createCollection(collectionName)
    } catch (e: MongoCommandException) {
        if (e.errorCode != NAMESPACE_EXISTS) throw e
    }
}

/**
 * Creates the indexes log queries need: utcTimestamp (newest first), plus (field, utcTimestamp) for each of
 * [fields], which serves "this field's value, in a time range". A no-op for indexes that already exist.
 */
internal suspend fun MongoDatabase.ensureLogIndexes(collectionName: String, fields: List<String>) {
    val newestFirst = Indexes.descending("utcTimestamp")
    val models = listOf(IndexModel(newestFirst)) +
            fields.map { IndexModel(Indexes.compoundIndex(Indexes.ascending(it), newestFirst)) }
    // createIndexes returns a cold Flow: nothing is sent until it is collected
    getCollection<BsonDocument>(collectionName).createIndexes(models).toList()
}
