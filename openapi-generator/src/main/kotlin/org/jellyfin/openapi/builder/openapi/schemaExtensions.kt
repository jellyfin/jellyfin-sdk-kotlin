package org.jellyfin.openapi.builder.openapi

import io.swagger.v3.oas.models.media.Schema

val Schema<*>.primaryType: String?
	get() = types?.singleOrNull { it != "null" } ?: type

val Schema<*>.isNullable: Boolean
	get() = oneOf.orEmpty().any { it.isNullSchema } || types.orEmpty().contains("null") || nullable == true

val Schema<*>.singleComposedSchema: Schema<*>?
	get() = anyOf?.singleOrNull()
		?: allOf?.singleOrNull()
		?: oneOf?.singleOrNull { !it.isNullSchema }

private val Schema<*>.isNullSchema: Boolean
	get() = `$ref` == null && (types?.singleOrNull() ?: type) == "null"
