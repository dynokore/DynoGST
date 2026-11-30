package com.dynokore.gst.access.bootstrap

import com.dynokore.gst.access.adapters.audit.OutboxGrantAudit
import com.dynokore.gst.access.adapters.events.AccessEventCatalogue
import com.dynokore.gst.access.adapters.events.AuthorityChangedPayloads
import com.dynokore.gst.access.adapters.events.InstallationOperatorReconciler
import com.dynokore.gst.access.adapters.events.InstallationOperatorStores
import com.dynokore.gst.access.adapters.events.StoredAuthorityVersions
import com.dynokore.gst.access.adapters.persistence.JooqAuthorityHeadStore
import com.dynokore.gst.access.adapters.persistence.JooqAuthorityIncarnationStore
import com.dynokore.gst.access.adapters.persistence.JooqGrantRepository
import com.dynokore.gst.access.adapters.persistence.JooqInstallationOperatorGrants
import com.dynokore.gst.access.adapters.persistence.jooq.Access
import com.dynokore.gst.access.domain.grant.IdentityRef
import com.dynokore.gst.access.domain.role.Role
import com.dynokore.platform.auditlog.AuditWriter
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.JdbcOutboxWriter
import com.dynokore.platform.outboxandqueue.OutboxSchema
import com.dynokore.platform.outboxandqueue.OutboxWriter
import com.dynokore.platform.serviceruntime.binding.BindingAutoConfiguration
import com.dynokore.platform.serviceruntime.binding.GstProperties
import com.dynokore.platform.serviceruntime.binding.SecretStore
import com.dynokore.platform.serviceruntime.composition.AuditLogWiring
import com.dynokore.platform.serviceruntime.composition.ModuleProperties
import com.dynokore.platform.serviceruntime.composition.TenancyJooqWiring
import com.dynokore.platform.serviceruntime.composition.TenancyKernelWiring
import com.dynokore.platform.serviceruntime.datasource.DatabaseCredentialsConfiguration
import com.dynokore.platform.serviceruntime.pool.LaneGateHolder
import com.dynokore.platform.serviceruntime.replica.AuthorityReplica
import com.dynokore.platform.tenancyjooq.TenancyJooq
import com.dynokore.platform.tenancykernel.TenantContextImpl
import com.dynokore.platform.tenancykernel.TransactionRunner
import com.dynokore.platform.tenancykernel.TransactionRunnerImpl
import org.jooq.DSLContext
import org.jooq.Schema
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import javax.sql.DataSource

/**
 * The operator step of the migration Job (INV-REQ-862 behaviour 6 (c) and (d), INV-T-29919): checks the whole input,
 * then lets [InstallationOperatorReconciler] write the difference as `access_runtime`. Its context holds the wiring of
 * [InstallationOperatorsStepWiring] only: no web server, scheduler, consumer or relay.
 */
object InstallationOperatorsStep {
    /** Runs the step with the command-line properties [args] of the Job and the value [operators] of the variable. */
    fun run(
        args: Array<String>,
        operators: String,
    ) {
        start(args).use { context ->
            // the form is compared as text: the enum binding of gst.form would also admit `private`
            val input = InstallationOperatorsInput.parse(context.environment.getProperty("gst.form"), operators)
            context
                .getBean(InstallationOperatorReconciler::class.java)
                .reconcile(input.operators, input.actor, input.runId)
        }
    }

    /** Starts the context of the step, without a web server. */
    internal fun start(args: Array<String>): ConfigurableApplicationContext =
        @Suppress("SpreadOperator") // run takes only a vararg; INV-Q-4629, INV-Q-7495 (CS-50)
        SpringApplicationBuilder(InstallationOperatorsStepWiring::class.java)
            .web(WebApplicationType.NONE)
            // as service-runtime's defaults: this instance is the pod's host name unless the configuration names it
            .properties("gst.instance-id=\${HOSTNAME:}")
            .run(*args)
}

/**
 * The checked input of the step. [parse] checks the whole value before anything is written and fails closed (NIST SP
 * 800-53 SI-10). No failure message repeats any part of the input, so none holds an identity reference.
 */
class InstallationOperatorsInput private constructor(
    val actor: String,
    val runId: String,
    val operators: List<IdentityRef>,
) {
    companion object {
        private const val FORM = "PRIVATE"
        private const val MAX_ACTOR = 128
        private const val MAX_IDENTITY_REF = 64
        private const val NOT_JSON = "$INSTALLATION_OPERATORS_VARIABLE is not one JSON value with distinct keys"
        private val RUN_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val ROOT_KEYS = setOf("actor", "runId", "rows")
        private val ROW_KEYS = setOf("identityRef", "role")
        private val json: JsonMapper =
            JsonMapper
                .builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build()

        fun parse(
            form: String?,
            text: String,
        ): InstallationOperatorsInput {
            require(form == FORM) { "$INSTALLATION_OPERATORS_VARIABLE is accepted only when gst.form is $FORM" }
            val root = read(text)
            require(root.isObject && root.propertyNames().toSet() == ROOT_KEYS) {
                "$INSTALLATION_OPERATORS_VARIABLE must be an object with exactly the keys actor, runId and rows"
            }
            val actor = textOf(root, "actor", "actor")
            // the audit log refuses a control character in an actor, so it is refused before any write
            require(
                actor.codePointCount(0, actor.length) in 1..MAX_ACTOR && actor.isNotBlank() &&
                    actor.none { it.isISOControl() },
            ) {
                "actor must be 1 to $MAX_ACTOR characters, not blank and without a control character"
            }
            val runId = textOf(root, "runId", "runId")
            require(RUN_ID.matches(runId)) { "runId must be a lower-case UUID" }
            val rows = root.get("rows")
            require(rows.isArray) { "rows must be a list" }
            val operators = rows.values().mapIndexed { index, row -> operatorOf(row, index + 1) }
            require(operators.toSet().size == operators.size) { "an identityRef occurs twice in rows" }
            return InstallationOperatorsInput(actor, runId, operators)
        }

        private fun operatorOf(
            row: JsonNode,
            number: Int,
        ): IdentityRef {
            require(row.isObject && row.propertyNames().toSet() == ROW_KEYS) {
                "row $number must be an object with exactly the keys identityRef and role"
            }
            val role = textOf(row, "role", "role of row $number")
            require(role == Role.DEPLOYMENT_OPERATOR.wire) {
                "the role of row $number must be ${Role.DEPLOYMENT_OPERATOR.wire}"
            }
            val identity = textOf(row, "identityRef", "identityRef of row $number")
            require(isIdentityRef(identity)) {
                "the identityRef of row $number must be 1 to $MAX_IDENTITY_REF characters, without a control " +
                    "character and without a leading or trailing blank"
            }
            return IdentityRef(identity)
        }

        private fun isIdentityRef(value: String): Boolean =
            // counted as the domain's IdentityRef counts, in UTF-16 units
            value.length in 1..MAX_IDENTITY_REF &&
                value.none { it.isISOControl() } &&
                !isBlank(value.first()) &&
                !isBlank(value.last()) &&
                // half of a surrogate pair is no character: the database would store another text
                value.codePoints().noneMatch { it in Char.MIN_SURROGATE.code..Char.MAX_SURROGATE.code }

        private fun isBlank(char: Char): Boolean = Character.isWhitespace(char) || Character.isSpaceChar(char)

        private fun textOf(
            node: JsonNode,
            key: String,
            name: String,
        ): String {
            val value = node.get(key)
            require(value.isString) { "$name must be a text" }
            return value.stringValue()
        }

        // the parser's own message quotes the input, so neither it nor the cause is passed on
        @Suppress("SwallowedException")
        private fun read(text: String): JsonNode =
            try {
                json.readTree(text)
            } catch (e: JacksonException) {
                throw IllegalArgumentException(NOT_JSON)
            }
    }
}

/**
 * The context of the step, in the manner of service-runtime's MigrationRunnerConfiguration: the SecretStore binding,
 * Spring Boot's application DataSource (`spring.datasource.*`) with the runtime credential read through SecretStore,
 * the transaction runner with the signed tenant binding, tenancy-jooq, the outbox and audit writers and the reconciler.
 * It has no stereotype annotation on purpose: the component scan of [AccessApplication] must not find it.
 */
@ImportAutoConfiguration(
    BindingAutoConfiguration::class,
    DataSourceAutoConfiguration::class,
    TenancyJooqWiring::class,
    AuditLogWiring::class,
)
@Import(DatabaseCredentialsConfiguration::class)
@EnableConfigurationProperties(ModuleProperties::class)
internal class InstallationOperatorsStepWiring {
    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun accessSchema(): Schema = Access.ACCESS

    @Bean
    fun eventCatalogue(): EventCatalogue = AccessEventCatalogue.load()

    @Bean
    fun tenantContext() = TenantContextImpl()

    // service-runtime's own factory methods build the runner with the signed tenant binding: service code wraps no
    // DataSource. They are called here because their bean conditions need a DataSource that is registered earlier
    @Suppress("LongParameterList") // the parameters of the library's factory method
    @Bean
    fun transactionRunner(
        dataSource: DataSource,
        tenants: TenantContextImpl,
        environment: Environment,
        secrets: ObjectProvider<SecretStore>,
        lanes: ObjectProvider<LaneGateHolder>,
        authority: ObjectProvider<AuthorityReplica>,
    ): TransactionRunnerImpl {
        val wiring = TenancyKernelWiring()
        return wiring.transactionRunner(
            dataSource,
            tenants,
            environment,
            lanes,
            wiring.installationBindingKey(secrets),
            authority,
        )
    }

    @Suppress("LongParameterList") // one argument per input of the writer, as service-runtime's own wiring takes them
    @Bean
    fun outboxWriter(
        tenants: TenantContextImpl,
        tx: TransactionRunner,
        catalogue: EventCatalogue,
        gst: GstProperties,
        modules: ModuleProperties,
        clock: Clock,
    ): OutboxWriter {
        val schema = modules.requireSchema()
        return JdbcOutboxWriter(
            TenancyJooq.dslContext(OutboxSchema.jooqTables(schema), tenants, tx),
            schema,
            gst.requireService(),
            gst.requireInstanceId(),
            catalogue,
            clock,
        )
    }

    @Suppress("LongParameterList") // one collaborator per port of the reconciliation
    @Bean
    fun installationOperatorReconciler(
        tenants: TenantContextImpl,
        tx: TransactionRunner,
        dsl: DSLContext,
        outbox: OutboxWriter,
        audit: AuditWriter,
        clock: Clock,
    ): InstallationOperatorReconciler {
        // the step reads and writes grants only; a consent-derived scope is never one of them, so it covers nothing
        val grants = JooqGrantRepository(dsl, tenants, clock, { false })
        val incarnations = JooqAuthorityIncarnationStore(dsl, clock)
        val mapper: ObjectMapper = JsonMapper.builder().build()
        return InstallationOperatorReconciler(
            tenants,
            tx,
            InstallationOperatorStores(
                grants,
                JooqInstallationOperatorGrants(dsl, grants),
                StoredAuthorityVersions(dsl),
                JooqAuthorityHeadStore(dsl),
                incarnations,
            ),
            outbox,
            AuthorityChangedPayloads(mapper, incarnations),
            OutboxGrantAudit(audit, tenants),
            clock,
        )
    }
}
