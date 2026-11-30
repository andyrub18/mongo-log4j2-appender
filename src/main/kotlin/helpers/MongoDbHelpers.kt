package io.github.andyrub18.helpers

import com.mongodb.client.model.CreateCollectionOptions
import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.Indexes
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import kotlinx.coroutines.flow.toList
import org.bson.BsonDocument

/**
 * Checks if a collection with the given name exists in the database.
 */
internal suspend fun MongoDatabase.collectionExists(collectionName: String): Boolean {
    val collections = this.listCollectionNames().toList()
    return collections.contains(collectionName)
}

/**
 * Verifies the collection exists. If it doesn't, create it using the Collection Creation Options provided.
 */
internal suspend fun MongoDatabase.verifyCollectionExists(
    collectionName: String,
    createOptions: CreateCollectionOptions = CreateCollectionOptions()
) {
    if (this.collectionExists(collectionName)) return

    runCatching {
        this.createCollection(collectionName, createOptions)
    } // handled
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