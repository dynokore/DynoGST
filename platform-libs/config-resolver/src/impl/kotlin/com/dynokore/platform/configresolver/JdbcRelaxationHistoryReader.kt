package com.dynokore.platform.configresolver

import org.jooq.DSLContext
import java.time.LocalDate

/**
 * [RelaxationHistoryReader] over [JdbcPolicyReader] (the value in force on a day), [JdbcSettingStore] (the days a
 * stored version takes effect) and [JdbcSettingWrites] (the stored relaxation reference and its acknowledgements), in
 * the caller's open tenant transaction. The days resolved are the start day and every stored `effective_from` of the
 * key for the tenant inside (from, to]; between two such days the value is the one of the earlier day. Reads only;
 * holds no state.
 */
class JdbcRelaxationHistoryReader(
    dsl: DSLContext,
    private val catalogue: VariationPointCatalogue,
    form: DeploymentForm,
    schema: String,
) : RelaxationHistoryReader {
    private val policy = JdbcPolicyReader(dsl, catalogue, form, schema)
    private val writes = JdbcSettingWrites(dsl, schema)
    private val store = JdbcSettingStore(dsl, schema)

    override fun acknowledgementsDuring(
        key: VariationPointKey,
        scope: PolicyScope,
        from: LocalDate,
        to: LocalDate,
    ): List<RelaxationHistoryEntry> {
        val tenant = requireNotNull(scope.tenant) { "a relaxation is read for a tenant scope" }
        require(!to.isBefore(from)) { "the period ends before it starts: $from to $to" }
        val days = listOf(from) + store.effectiveDatesBetween(key, tenant, from, to)
        val found = LinkedHashMap<java.util.UUID, RelaxationHistoryEntry>()
        for (day in days) {
            val resolved = policy.resolve(key, scope, day)
            val settingId =
                when (val source = resolved.source) {
                    is PolicySource.Override -> source.settingId
                    is PolicySource.Profile -> source.settingId
                    PolicySource.CatalogueDefault -> continue
                }
            val relaxation = writes.relaxationOf(tenant, settingId) ?: continue
            val looser = looserKeys(key, resolved.selected)
            for (row in writes.acknowledgements(tenant, relaxation)) {
                found.putIfAbsent(row.acknowledgement.id, RelaxationHistoryEntry(key, looser, row.acknowledgement))
            }
        }
        return found.values.toList()
    }

    private fun looserKeys(
        key: VariationPointKey,
        selected: List<SelectedOption>,
    ): List<String> {
        val definition = catalogue.require(key)
        return selected.map { it.key }.filter { definition.option(it)?.strictness == Strictness.LOOSER }
    }
}
