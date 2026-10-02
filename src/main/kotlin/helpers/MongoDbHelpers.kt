package io.github.andyruban.helpers

import com.mongodb.client.model.CreateCollectionOptions
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import kotlinx.coroutines.flow.toList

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