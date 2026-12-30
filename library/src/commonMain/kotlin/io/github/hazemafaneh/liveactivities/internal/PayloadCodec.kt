package io.github.hazemafaneh.liveactivities.internal

import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer

/**
 * Serializes user-supplied `@Serializable` attributes and content states to JSON.
 *
 * Resolves the serializer reflectively from the value's class, so callers do not need a reified
 * type parameter. Works on every target.
 */
@OptIn(InternalSerializationApi::class)
internal object PayloadCodec {

    const val TYPE_FIELD: String = "type"

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Suppress("UNCHECKED_CAST")
    fun serializerOf(value: Any): KSerializer<Any> =
        value::class.serializer() as KSerializer<Any>

    fun encode(value: Any): String = json.encodeToString(serializerOf(value), value)

    /**
     * Encodes a content state, adding its serial name as `type` unless it has such a field.
     *
     * That is how kotlinx serialization marks the subclass of a sealed type. It lets the state be
     * read back as the sealed type, here and in the widget.
     */
    fun encodeState(value: Any): String {
        val serializer = serializerOf(value)
        val element = json.encodeToJsonElement(serializer, value)
        if (element !is JsonObject || TYPE_FIELD in element) return element.toString()
        val type = TYPE_FIELD to JsonPrimitive(serializer.descriptor.serialName)
        return JsonObject(mapOf(type) + element).toString()
    }

    /** The `type` field of an encoded state, if it has one. */
    fun typeOf(payload: String): String? = runCatching {
        json.parseToJsonElement(payload).jsonObject[TYPE_FIELD]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    /** The UTF-8 byte size of [payload], used to enforce the iOS 4 KB payload limit. */
    fun byteSize(payload: String): Int = payload.encodeToByteArray().size
}
