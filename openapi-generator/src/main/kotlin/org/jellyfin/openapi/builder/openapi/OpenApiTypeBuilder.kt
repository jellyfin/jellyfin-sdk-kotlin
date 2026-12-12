package org.jellyfin.openapi.builder.openapi

import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.ParameterizedTypeName
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.plusParameter
import com.squareup.kotlinpoet.TypeName
import io.swagger.v3.oas.models.media.ArraySchema
import io.swagger.v3.oas.models.media.BinarySchema
import io.swagger.v3.oas.models.media.BooleanSchema
import io.swagger.v3.oas.models.media.ComposedSchema
import io.swagger.v3.oas.models.media.DateTimeSchema
import io.swagger.v3.oas.models.media.IntegerSchema
import io.swagger.v3.oas.models.media.JsonSchema
import io.swagger.v3.oas.models.media.MapSchema
import io.swagger.v3.oas.models.media.NumberSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.media.UUIDSchema
import net.pearx.kasechange.CaseFormat
import net.pearx.kasechange.toPascalCase
import org.jellyfin.openapi.OpenApiGeneratorError
import org.jellyfin.openapi.constants.Packages
import org.jellyfin.openapi.constants.Types
import org.jellyfin.openapi.hooks.ApiTypePath
import org.jellyfin.openapi.hooks.TypeBuilderHook
import org.jellyfin.openapi.hooks.TypePath

@Suppress("TooManyFunctions")
class OpenApiTypeBuilder(
	private val hooks: Collection<TypeBuilderHook>,
) {
	fun build(path: TypePath, schema: Schema<*>): TypeName =
		buildWithHooks(path, schema) ?: buildSchema(path, schema)

	private fun buildWithHooks(path: TypePath, data: Schema<*>): TypeName? {
		for (hook in hooks) {
			val result = hook.onBuildType(path, data, this)
			if (result != null) return result
		}

		return null
	}

	@Suppress("ComplexMethod")
	fun buildSchema(path: TypePath, schema: Schema<*>): TypeName = when {
		// Use referenced type
		schema.`$ref` != null -> buildReference(schema.`$ref`)
		// Use type based on schema class
		else -> when (schema) {
			// Primitives
			is StringSchema -> buildString()
			is BooleanSchema -> buildBoolean()
			// Numbers (will base the type on "format")
			is NumberSchema -> buildNumber(schema)
			is IntegerSchema -> buildNumber(schema)
			// Time
			is DateTimeSchema -> buildDateTime()
			// UUID
			is UUIDSchema -> buildUUIDType()
			// Binary
			is BinarySchema -> buildBinary()
			// Collections
			is ArraySchema -> buildArrayType(path, schema)
			is MapSchema -> buildMapType(path, schema)
			// Composed
			is ComposedSchema -> schema.singleComposedSchema?.let { buildSchema(path, it) }
				?: throw UnknownTypeError(schema.type, schema.format)
			// OpenAPI 3.1 uses JsonSchema for all types
			is JsonSchema -> buildJsonSchema(path, schema)
			else -> when {
				// Special handling for empty schema - all valid JSON is allowed
				schema.isEmpty() -> buildJsonElement()
				else -> throw UnknownTypeError(schema.type, schema.format)
			}
		}.copy(
			// Add nullability
			nullable = schema.isNullable,
			// Remove tags when set
			tags = emptyMap()
		)
	}

	private fun buildJsonSchema(path: TypePath, schema: JsonSchema): TypeName {
		val composedSchema = schema.singleComposedSchema
		val primaryType = schema.primaryType

		return when {
			composedSchema != null -> buildSchema(path, composedSchema)

			primaryType == "string" -> when (schema.format) {
				"date-time" -> buildDateTime()
				"uuid" -> buildUUIDType()
				"binary" -> buildBinary()
				else -> buildString()
			}

			primaryType == "boolean" -> buildBoolean()
			primaryType == "integer" || primaryType == "number" -> buildNumber(schema)
			primaryType == "array" -> buildArrayType(path, schema)
			primaryType == "object" && schema.additionalProperties is Schema<*> -> buildMapType(path, schema)

			schema.types.isNullOrEmpty() && schema.isEmpty() -> buildJsonElement()

			else -> throw UnknownTypeError(schema.types?.toString(), schema.format)
		}
	}

	fun buildNumber(schema: Schema<*>) = when (schema.format) {
		"int32" -> Types.INT
		"int64" -> Types.LONG
		"double" -> Types.DOUBLE
		"float" -> Types.FLOAT
		else -> throw UnknownTypeError(schema.primaryType, schema.format)
	}

	fun buildString() = Types.STRING
	fun buildBoolean() = Types.BOOLEAN
	fun buildDateTime() = Types.DATETIME
	fun buildUUIDType() = Types.UUID

	fun buildArrayType(path: TypePath, schema: Schema<*>): ParameterizedTypeName {
		val type = when {
			// Parameters in API operations use less-strict Collection interface
			path is ApiTypePath && path.isParameterType() -> Types.COLLECTION
			// Everything else uses stricter List interface
			else -> Types.LIST
		}

		return type.plusParameter(buildSchema(path, schema.items as Schema<*>))
	}

	fun buildMapType(path: TypePath, schema: Schema<*>) = Types.MAP
		.plusParameter(Types.STRING)
		.plusParameter(buildSchema(path, schema.additionalProperties as Schema<*>))

	fun buildReference(reference: String) = ClassName(
		Packages.MODEL,
		reference
			.removePrefix("#/components/schemas/")
			.toPascalCase(from = CaseFormat.CAPITALIZED_CAMEL)
	)

	fun buildBinary() = Types.BYTE_ARRAY

	fun buildJsonElement() = Types.JSON_ELEMENT

	@Suppress("ComplexMethod")
	private fun <T> Schema<T>.isEmpty(): Boolean =
		type == null &&
			format == null &&
			`$ref` == null &&
			allOf == null &&
			anyOf == null &&
			oneOf == null &&
			multipleOf == null &&
			maxProperties == null &&
			minProperties == null &&
			required == null &&
			not == null &&
			properties == null &&
			additionalProperties == null &&
			nullable == null &&
			discriminator == null &&
			xml == null &&
			enum == null

	class UnknownTypeError(
		type: String?,
		format: String?,
	) : OpenApiGeneratorError("Unknown type $type with format $format")
}
