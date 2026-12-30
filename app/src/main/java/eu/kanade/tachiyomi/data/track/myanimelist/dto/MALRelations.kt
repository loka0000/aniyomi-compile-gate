package eu.kanade.tachiyomi.data.track.myanimelist.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The entries one anime is tied to on the service: its sequels, its precursors and the rest. */
@Serializable
data class MALRelations(
    val data: List<MALRelation> = emptyList(),
)

@Serializable
data class MALRelation(
    @SerialName("relation_type")
    val relationType: String,
    val node: MALRelationNode,
)

@Serializable
data class MALRelationNode(
    val id: Long,
)
