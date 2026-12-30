package io.github.hazemafaneh.liveactivities.internal

import io.github.hazemafaneh.liveactivities.LiveActivityAttributes
import io.github.hazemafaneh.liveactivities.LiveActivityContentState
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SealedClassSerializer
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import kotlinx.serialization.serializerOrNull
import kotlin.reflect.KClass

/**
 * Serializes user-supplied `@Serializable` attributes and content states to and from JSON.
 *
 * Decoding resolves the concrete type by its class name via JVM reflection, so this codec is
 * Android-only. Types that are not annotated with `@Serializable` cannot be persisted.
 */
@OptIn(ExperimentalSerializationApi::class, InternalSerializationApi::class)
internal object ActivityCodec {

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Suppress("UNCHECKED_CAST")
    fun encode(value: Any): String {
        val serializer = value::class.serializer() as KSerializer<Any>
        return json.encodeToString(serializer, value)
    }

    fun decodeAttributes(className: String, payload: String): LiveActivityAttributes =
        decode(className, payload) as LiveActivityAttributes

    fun decodeState(className: String, payload: String): LiveActivityContentState =
        decode(className, payload) as LiveActivityContentState

    /**
     * Decodes the state that follows [current]. Usually that has the same class, but if they
     * belong to a sealed type the payload's `type` field may name another subclass.
     */
    fun decodeNextState(current: LiveActivityContentState, payload: String): LiveActivityContentState {
        val serializer = current::class.serializer()
        val typeIsOwnField = PayloadCodec.TYPE_FIELD in serializer.descriptor.elementNames
        val sealed = if (typeIsOwnField || PayloadCodec.typeOf(payload) == null) {
            null
        } else {
            supertypesOf(current::class.java).firstNotNullOfOrNull {
                it.kotlin.serializerOrNull() as? SealedClassSerializer<*>
            }
        }
        return json.decodeFromString(sealed ?: serializer, payload) as LiveActivityContentState
    }

    private fun supertypesOf(type: Class<*>): Sequence<Class<*>> = sequence {
        val parents = listOfNotNull(type.superclass) + type.interfaces
        yieldAll(parents)
        parents.forEach { yieldAll(supertypesOf(it)) }
    }

    fun <T : Any> decode(type: KClass<T>, payload: String): T =
        json.decodeFromString(type.serializer(), payload)

    private fun decode(className: String, payload: String): Any {
        val serializer = Class.forName(className).kotlin.serializer()
        return json.decodeFromString(serializer, payload)
    }
}
