package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore

/** Applies a parsed adapter batch atomically into the entity graph. */
object EntityBatchApplier {
    data class AppliedBatch(
        val entityCount: Int,
        val relationCount: Int,
        val skippedRelations: Int,
    )

    fun apply(
        core: EntityGraphCore,
        batch: EntitySyncResult.Batch,
        nowMs: Long = System.currentTimeMillis(),
    ): AppliedBatch {
        var relationCount = 0
        var skippedRelations = 0
        core.transaction {
            val ids = HashMap<EntityKey, Long>()
            for (record in batch.entities) {
                val id = core.upsertEntity(record, nowMs = nowMs)
                ids[EntityKey.of(record)] = id
            }
            for (relation in batch.relations) {
                val subjectId = ids[relation.subjectKey]
                val objectId = ids[relation.objectKey]
                if (subjectId == null || objectId == null || subjectId == objectId) {
                    skippedRelations += 1
                    continue
                }
                core.insertRelation(
                    subjectId = subjectId,
                    predicate = relation.predicate,
                    objectId = objectId,
                    weight = relation.weight,
                )
                relationCount += 1
            }
        }
        return AppliedBatch(
            entityCount = batch.entities.size,
            relationCount = relationCount,
            skippedRelations = skippedRelations,
        )
    }
}
