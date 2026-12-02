package com.dynokore.gst.payload.adapters.packs

import com.dynokore.gst.payload.adapters.persistence.jooq.tables.RulePackReplica
import com.dynokore.platform.tenancykernel.TenantId
import org.jooq.DSLContext
import org.jooq.DataType
import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType

/**
 * The replica of the schematron and severity-override pack versions over `payload.rule_pack_replica`
 * (INV-AC-27183), jOOQ only. It opens no transaction: every write commits or rolls back with the inbox consumer's
 * transaction. The table is of tenancy class REFERENCE (INV-T-30671): the rows are the platform tenant's, read under
 * the binding of any tenant, and every write is a definer function that answers the platform binding only. Every
 * statement names the pack type and the pack identifier with the version.
 */
class JooqRulePackReplica(
    private val dsl: DSLContext,
) {
    private val table = RulePackReplica.RULE_PACK_REPLICA
    private val platform = TenantId.PLATFORM.value

    /**
     * Inserts the version once. A second delivery with equal contents (jsonb equality) is [StageResult.UNCHANGED]; the
     * same version with other contents is [StageResult.CONFLICT] and nothing is written.
     */
    fun stage(
        packType: String,
        packIdentifier: String,
        version: String,
        contentsJson: String,
    ): StageResult {
        val contents = DSL.cast(contentsJson, SQLDataType.JSONB)
        val inserted =
            call(
                "store_rule_pack_version",
                SQLDataType.BOOLEAN,
                DSL.`val`(packType, SQLDataType.CLOB),
                DSL.`val`(packIdentifier, SQLDataType.CLOB),
                DSL.`val`(version, SQLDataType.CLOB),
                contents,
            ) == true
        if (inserted) return StageResult.STORED
        val same = dsl.fetchExists(table, key(packType, packIdentifier, version).and(table.CONTENTS.eq(contents)))
        return if (same) StageResult.UNCHANGED else StageResult.CONFLICT
    }

    /**
     * Marks exactly the pair active and every other row of [packType] inactive (the others first, in the function).
     * A pair that is not staged is never invented: [IllegalStateException], so the inbox retries it.
     * Returns true when a row changed.
     */
    fun activate(
        packType: String,
        packIdentifier: String,
        version: String,
    ): Boolean {
        check(dsl.fetchExists(table, key(packType, packIdentifier, version))) { "the pack version is not staged yet" }
        return call(
            "activate_rule_pack_version",
            SQLDataType.BOOLEAN,
            DSL.`val`(packType, SQLDataType.CLOB),
            DSL.`val`(packIdentifier, SQLDataType.CLOB),
            DSL.`val`(version, SQLDataType.CLOB),
        ) == true
    }

    /** The active row of [packType] with its contents, or null when none is active for the tenant. */
    fun active(packType: String): ReplicaPack? =
        dsl
            .selectFrom(table)
            .where(
                table.TENANT_ID
                    .eq(platform)
                    .and(table.PACK_TYPE.eq(packType))
                    .and(table.ACTIVE.isTrue),
            ).fetchOne()
            ?.let {
                ReplicaPack(
                    checkNotNull(it.packIdentifier),
                    checkNotNull(it.packVersion),
                    checkNotNull(it.contents).data(),
                )
            }

    /** The contents of a staged version of the tenant, or null. */
    fun contentsOf(
        packType: String,
        packIdentifier: String,
        version: String,
    ): String? =
        dsl
            .selectFrom(table)
            .where(key(packType, packIdentifier, version))
            .fetchOne()
            ?.contents
            ?.data()

    /**
     * The contents of the one row of the bound tenant with [packType] and [version], or null when there is none.
     * Rows of two pack identifiers holding that version are [IllegalStateException] (fail closed, INV-REQ-776).
     */
    fun contentsOfVersion(
        packType: String,
        version: String,
    ): String? {
        val rows =
            dsl
                .selectFrom(table)
                .where(
                    table.TENANT_ID
                        .eq(platform)
                        .and(table.PACK_TYPE.eq(packType))
                        .and(table.PACK_VERSION.eq(version)),
                ).limit(2)
                .fetch()
        check(rows.size <= 1) { "two pack identifiers hold the $packType version $version" }
        return rows.firstOrNull()?.contents?.data()
    }

    private fun key(
        packType: String,
        packIdentifier: String,
        version: String,
    ) = table.TENANT_ID
        .eq(platform)
        .and(table.PACK_TYPE.eq(packType))
        .and(table.PACK_IDENTIFIER.eq(packIdentifier))
        .and(table.PACK_VERSION.eq(version))

    /** One definer function of schema `payload`, called by a select (tenancy-jooq refuses a generated routine). */
    private fun <T : Any> call(
        function: String,
        type: DataType<T>,
        vararg arguments: Field<*>,
    ): T? = dsl.select(DSL.function(DSL.name("payload", function), type, *arguments)).fetchSingle().value1()
}
