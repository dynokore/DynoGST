package com.dynokore.gst.submission.bootstrap

import com.dynokore.platform.outboxandqueue.CatalogueEntry
import com.dynokore.platform.outboxandqueue.EventCatalogue
import com.dynokore.platform.outboxandqueue.TopicsYamlCatalogue
import com.dynokore.platform.productruntime.PlatformEventCatalogue
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The events submission-svc may emit (INV-REQ-815 behaviour 2): the nine of model/architecture/events.yaml it
 * produces, each on the topic its AsyncAPI channel names. The emission guard of the outbox refuses any other type.
 * The catalogue also lists the one event it consumes, produced by payload-svc, so the consumer can read its topic.
 * Its one replay pair, with console-bff (INV-AC-29141), is taken from the pinned event-log/topics.yaml.
 */
@Configuration(proxyBeanMethods = false)
class EventConfiguration {
    /**
     * The responder answers every request it reads with the sources it has and then completes it, so a pair is listed
     * only together with the sources its consumer asks for: only the two rows named here are taken. A file without
     * exactly one of each stops the start-up.
     */
    @Bean
    fun eventCatalogue(): EventCatalogue {
        val topics = TopicsYamlCatalogue.parse(resourceText(SubmissionEvents.TOPICS_RESOURCE))
        return EventCatalogue(
            SubmissionEvents.entries + SubmissionEvents.consumed + SubmissionEvents.platformEntries +
                SubmissionEvents.breakGlassEntry + SubmissionEvents.auditEntry,
            listOf(topics.replayTopics().single { it.topic == SubmissionEvents.CONSOLE_BFF_REPLAY_TOPIC }),
            listOf(topics.requestTopics().single { it.topic == SubmissionEvents.CONSOLE_BFF_REPLAY_REQUEST_TOPIC }),
        )
    }

    private fun resourceText(name: String): String =
        checkNotNull(EventConfiguration::class.java.classLoader.getResourceAsStream(name)) {
            "$name is not on the classpath"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
}

object SubmissionEvents {
    const val SERVICE = "submission-svc"

    /** The event-log topic catalogue of the pinned platform-contracts bundle, staged by submission-contract. */
    const val TOPICS_RESOURCE = "gst/contracts/event-log/topics.yaml"

    /** The replay topic of the (submission-svc, console-bff) pair and the request topic of console-bff. */
    const val CONSOLE_BFF_REPLAY_TOPIC = "gst.submission.replay-console-bff.v1"
    const val CONSOLE_BFF_REPLAY_REQUEST_TOPIC = "gst.console-bff.replay-requested.v1"
    private const val TYPE_PREFIX = "com.dynokore.gst.submission."

    /** Event type (the AsyncAPI message name) to topic (the channel address). */
    val topicByType: Map<String, String> =
        listOf(
            "SubmissionDespatched" to "gst.submission.submission-despatched.v1",
            "SubmissionAcknowledged" to "gst.submission.submission-acknowledged.v1",
            "SubmissionFailed" to "gst.submission.submission-failed.v1",
            "ReadinessChanged" to "gst.submission.readiness-changed.v1",
            "ComplianceAlertValuesMeasured" to "gst.submission.compliance-alert-values-measured.v1",
            "DocumentCodeRaised" to "gst.submission.document-code-raised.v1",
            "SubmissionTypeDecided" to "gst.submission.submission-type-decided.v1",
            "UnsubmittedDocumentCountMeasured" to "gst.submission.unsubmitted-document-count-measured.v1",
            "NetDerivationRequested" to "gst.submission.net-derivation-requested.v1",
        ).associate { (name, topic) -> "$TYPE_PREFIX$name.v1" to topic }

    val entries: List<CatalogueEntry> =
        topicByType.map { (type, topic) ->
            CatalogueEntry(type, topic, setOf(SERVICE), contentTopic = false, retainedWhileResolvable = false)
        }

    /**
     * The two platform events the job runtime of service-runtime writes through the outbox (INV-Q-16766 A): the
     * emission guard refuses any type the catalogue lacks. Another platform event is catalogued by the task that
     * emits it.
     */
    val platformEntries: List<CatalogueEntry> =
        listOf(PlatformEventCatalogue.JOB_RUN_RECORDED, PlatformEventCatalogue.JOB_REGISTERED).map { event ->
            CatalogueEntry(
                event.eventType,
                checkNotNull(event.topic),
                setOf(CatalogueEntry.EVERY_SERVICE),
                contentTopic = false,
                recordTopic = false,
                retainedWhileResolvable = false,
            )
        }

    /** `AuditEntryRecorded`: the audit entry of a drain by a machine principal is written through the outbox. */
    val auditEntry: List<CatalogueEntry> =
        listOf(
            CatalogueEntry(
                PlatformEventCatalogue.AUDIT_ENTRY_RECORDED.eventType,
                checkNotNull(PlatformEventCatalogue.AUDIT_ENTRY_RECORDED.topic),
                setOf(CatalogueEntry.EVERY_SERVICE),
                contentTopic = false,
                recordTopic = true,
                retainedWhileResolvable = false,
            ),
        )

    const val PAYLOAD_READY_TOPIC = "gst.payload.payload-ready.v1"

    const val PERIOD_EXTENDED_TOPIC = "gst.tenancy.period-extended.v1"
    const val PERIOD_EXTENDED_TYPE = "com.dynokore.gst.tenancy.PeriodExtended.v1"

    const val CANONICAL_VERSION_CREATED_TOPIC = "gst.canonical.canonical-version-created.v1"
    const val CANONICAL_VERSION_CREATED_TYPE = "com.dynokore.gst.canonical.CanonicalVersionCreated.v1"

    const val PERIOD_DUE_DATE_CHANGED_TOPIC = "gst.tenancy.period-due-date-changed.v1"
    const val PERIOD_DUE_DATE_CHANGED_TYPE = "com.dynokore.gst.tenancy.PeriodDueDateChanged.v1"

    const val PERIOD_RECORDS_CHANGED_TOPIC = "gst.tenancy.period-records-changed.v1"
    const val PERIOD_RECORDS_CHANGED_TYPE = "com.dynokore.gst.tenancy.PeriodRecordsChanged.v1"

    const val ENTITY_PROFILE_CHANGED_TOPIC = "gst.tenancy.entity-profile-changed.v1"
    const val ENTITY_PROFILE_CHANGED_TYPE = "com.dynokore.gst.tenancy.EntityProfileChanged.v1"

    const val IDENTITY_TRIPLE_CORRECTED_TOPIC = "gst.masterdata.identity-triple-corrected.v1"
    const val IDENTITY_TRIPLE_CORRECTED_TYPE = "com.dynokore.gst.masterdata.IdentityTripleCorrected.v1"

    const val ORGANISATION_STRUCTURE_CHANGED_TOPIC = "gst.tenancy.organisation-structure-changed.v1"
    const val ORGANISATION_STRUCTURE_CHANGED_TYPE = "com.dynokore.gst.tenancy.OrganisationStructureChanged.v1"

    const val FEED_HEALTH_CHANGED_TOPIC = "gst.ingestion.feed-health-changed.v1"
    const val FEED_HEALTH_CHANGED_TYPE = "com.dynokore.gst.ingestion.FeedHealthChanged.v1"

    const val AGGREGATE_WINDOW_CHANGED_TOPIC = "gst.aggregation.aggregate-window-changed.v1"
    const val AGGREGATE_WINDOW_CHANGED_TYPE = "com.dynokore.gst.aggregation.AggregateWindowChanged.v1"

    const val DOCUMENT_HELD_TOPIC = "gst.canonical.document-held.v1"
    const val DOCUMENT_HELD_TYPE = "com.dynokore.gst.canonical.DocumentHeld.v1"

    const val DOCUMENT_RELEASED_TOPIC = "gst.canonical.document-released.v1"
    const val DOCUMENT_RELEASED_TYPE = "com.dynokore.gst.canonical.DocumentReleased.v1"

    const val ACCESS_POINT_ROUTE_CHANGED_TOPIC = "gst.transport.access-point-route-changed.v1"
    const val ACCESS_POINT_ROUTE_CHANGED_TYPE = "com.dynokore.gst.transport.AccessPointRouteChanged.v1"

    const val ACKNOWLEDGEMENT_RECEIVED_TOPIC = "gst.transport.acknowledgement-received.v1"
    const val ACKNOWLEDGEMENT_RECEIVED_TYPE = "com.dynokore.gst.transport.AcknowledgementReceived.v1"

    const val PRIOR_SUBMISSION_EVIDENCE_IMPORTED_TOPIC = "gst.evidence.prior-submission-evidence-imported.v1"
    const val PRIOR_SUBMISSION_EVIDENCE_IMPORTED_TYPE = "com.dynokore.gst.evidence.PriorSubmissionEvidenceImported.v1"

    const val NET_DERIVATION_REFUSED_TOPIC = "gst.canonical.net-derivation-refused.v1"
    const val NET_DERIVATION_REFUSED_TYPE = "com.dynokore.gst.canonical.NetDerivationRefused.v1"

    const val RULE_PACK_STAGED_TOPIC = "gst.platform.rule-pack-staged.v1"
    const val RULE_PACK_STAGED_TYPE = "com.dynokore.gst.platform.RulePackStaged.v1"

    const val RULE_PACK_ACTIVATED_TOPIC = "gst.platform.rule-pack-activated.v1"
    const val RULE_PACK_ACTIVATED_TYPE = "com.dynokore.gst.platform.RulePackActivated.v1"

    const val MAPPING_PACK_ACTIVATED_TOPIC = "gst.rules.mapping-pack-activated.v1"
    const val MAPPING_PACK_ACTIVATED_TYPE = "com.dynokore.gst.rules.MappingPackActivated.v1"

    const val UNREVIEWED_ACTIVATION_RECORDED_TOPIC = "gst.rules.unreviewed-activation-recorded.v1"
    const val UNREVIEWED_ACTIVATION_RECORDED_TYPE = "com.dynokore.gst.rules.UnreviewedActivationRecorded.v1"

    /**
     * `DocumentHeld` and `DocumentReleased` (producer canonical-svc, no content topic) feed the provisional register
     * entries (INV-REQ-570 behavior 2). `PayloadReady` (topics.yaml: producer payload-svc, content topic),
     * `PeriodExtended` (producer tenancy-svc, no content topic, INV-REQ-81), `CanonicalVersionCreated` (producer
     * canonical-svc, content topic) and `PeriodDueDateChanged` (producer tenancy-svc, no content topic), the last
     * two feeding the obligation register (INV-REQ-570), and `PeriodRecordsChanged` (producer tenancy-svc, no
     * content topic, INV-REQ-570), `EntityProfileChanged` (producer tenancy-svc, no content topic, INV-REQ-335, also
     * feeding the entity node table, INV-REQ-978), `OrganisationStructureChanged` (producer tenancy-svc, no content
     * topic, INV-REQ-978, the entity node table),
     * `AccessPointRouteChanged` (producer transport-svc, no content topic, INV-AC-23662, the connection replica),
     * `AcknowledgementReceived` (producer transport-svc, no content topic, INV-AC-24271, the acknowledgement writer),
     * `FeedHealthChanged` (producer ingestion-svc) and `AggregateWindowChanged` (producer aggregation-svc), no
     * content topic, the last two feeding the completeness rows (INV-REQ-792), and `IdentityTripleCorrected`
     * (producer masterdata-svc, no content topic, INV-REQ-1006, the stored corrections) and
     * `PriorSubmissionEvidenceImported` (producer evidence-svc, no content topic, INV-REQ-1109, the imported prior
     * evidence) and `MappingPackActivated` (producer rules-svc, no content topic, INV-REQ-980, the pack activation
     * history) and `UnreviewedActivationRecorded` (producer rules-svc, no content topic, INV-REQ-952, the unreviewed
     * pack activations the readiness run lists); submission-svc is only their subscriber.
     */
    val consumed: List<CatalogueEntry> =
        listOf(
            CatalogueEntry(
                "com.dynokore.gst.payload.PayloadReady.v1",
                PAYLOAD_READY_TOPIC,
                setOf("payload-svc"),
                contentTopic = true,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                PERIOD_EXTENDED_TYPE,
                PERIOD_EXTENDED_TOPIC,
                setOf("tenancy-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                CANONICAL_VERSION_CREATED_TYPE,
                CANONICAL_VERSION_CREATED_TOPIC,
                setOf("canonical-svc"),
                contentTopic = true,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                PERIOD_DUE_DATE_CHANGED_TYPE,
                PERIOD_DUE_DATE_CHANGED_TOPIC,
                setOf("tenancy-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                PERIOD_RECORDS_CHANGED_TYPE,
                PERIOD_RECORDS_CHANGED_TOPIC,
                setOf("tenancy-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                ENTITY_PROFILE_CHANGED_TYPE,
                ENTITY_PROFILE_CHANGED_TOPIC,
                setOf("tenancy-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                IDENTITY_TRIPLE_CORRECTED_TYPE,
                IDENTITY_TRIPLE_CORRECTED_TOPIC,
                setOf("masterdata-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                ORGANISATION_STRUCTURE_CHANGED_TYPE,
                ORGANISATION_STRUCTURE_CHANGED_TOPIC,
                setOf("tenancy-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                FEED_HEALTH_CHANGED_TYPE,
                FEED_HEALTH_CHANGED_TOPIC,
                setOf("ingestion-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                AGGREGATE_WINDOW_CHANGED_TYPE,
                AGGREGATE_WINDOW_CHANGED_TOPIC,
                setOf("aggregation-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                PRIOR_SUBMISSION_EVIDENCE_IMPORTED_TYPE,
                PRIOR_SUBMISSION_EVIDENCE_IMPORTED_TOPIC,
                setOf("evidence-svc"),
                contentTopic = false,
                recordTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                DOCUMENT_HELD_TYPE,
                DOCUMENT_HELD_TOPIC,
                setOf("canonical-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                DOCUMENT_RELEASED_TYPE,
                DOCUMENT_RELEASED_TOPIC,
                setOf("canonical-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                ACCESS_POINT_ROUTE_CHANGED_TYPE,
                ACCESS_POINT_ROUTE_CHANGED_TOPIC,
                setOf("transport-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                ACKNOWLEDGEMENT_RECEIVED_TYPE,
                ACKNOWLEDGEMENT_RECEIVED_TOPIC,
                setOf("transport-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                NET_DERIVATION_REFUSED_TYPE,
                NET_DERIVATION_REFUSED_TOPIC,
                setOf("canonical-svc"),
                contentTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                RULE_PACK_STAGED_TYPE,
                RULE_PACK_STAGED_TOPIC,
                setOf("rules-svc"),
                contentTopic = false,
                recordTopic = false,
                retainedWhileResolvable = true,
            ),
            CatalogueEntry(
                RULE_PACK_ACTIVATED_TYPE,
                RULE_PACK_ACTIVATED_TOPIC,
                setOf("rules-svc"),
                contentTopic = false,
                recordTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                MAPPING_PACK_ACTIVATED_TYPE,
                MAPPING_PACK_ACTIVATED_TOPIC,
                setOf("rules-svc"),
                contentTopic = false,
                recordTopic = false,
                retainedWhileResolvable = false,
            ),
            CatalogueEntry(
                UNREVIEWED_ACTIVATION_RECORDED_TYPE,
                UNREVIEWED_ACTIVATION_RECORDED_TOPIC,
                setOf("rules-svc"),
                contentTopic = false,
                recordTopic = false,
                retainedWhileResolvable = false,
            ),
        )

    /** `BreakGlassSessionChanged` (INV-Q-9119 A): a platform event of every service; submission-svc only reads it. */
    val breakGlassEntry: List<CatalogueEntry> =
        listOf(
            CatalogueEntry(
                PlatformEventCatalogue.BREAK_GLASS_SESSION_CHANGED.eventType,
                checkNotNull(PlatformEventCatalogue.BREAK_GLASS_SESSION_CHANGED.topic),
                setOf(CatalogueEntry.EVERY_SERVICE),
                contentTopic = false,
                recordTopic = false,
                retainedWhileResolvable = false,
            ),
        )
}
