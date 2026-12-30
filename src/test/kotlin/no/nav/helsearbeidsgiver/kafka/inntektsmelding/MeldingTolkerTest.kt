package no.nav.helsearbeidsgiver.kafka.inntektsmelding

import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifySequence
import kotlinx.serialization.SerializationException
import no.nav.hag.utils.bakgrunnsjobb.exposed.ExposedBakgrunnsjobRepository
import no.nav.helsearbeidsgiver.config.DatabaseConfig
import no.nav.helsearbeidsgiver.config.Repositories
import no.nav.helsearbeidsgiver.config.Services
import no.nav.helsearbeidsgiver.config.Tolkere
import no.nav.helsearbeidsgiver.config.configureTolkere
import no.nav.helsearbeidsgiver.dokumentkobling.DokumentkoblingService
import no.nav.helsearbeidsgiver.forespoersel.ForespoerselRepository
import no.nav.helsearbeidsgiver.forespoersel.ForespoerselService
import no.nav.helsearbeidsgiver.helsesjekker.HelseSjekkService
import no.nav.helsearbeidsgiver.innsending.InnsendingService
import no.nav.helsearbeidsgiver.inntekt.InntektService
import no.nav.helsearbeidsgiver.inntektsmelding.AvvistInntektsmeldingService
import no.nav.helsearbeidsgiver.inntektsmelding.InntektsmeldingRepository
import no.nav.helsearbeidsgiver.inntektsmelding.InntektsmeldingService
import no.nav.helsearbeidsgiver.mottak.MottakRepository
import no.nav.helsearbeidsgiver.pdl.FantIkkePersonException
import no.nav.helsearbeidsgiver.pdl.PdlService
import no.nav.helsearbeidsgiver.pdl.domene.FullPerson
import no.nav.helsearbeidsgiver.pdl.domene.PersonNavn
import no.nav.helsearbeidsgiver.refusjon.RefusjonUtfallRepository
import no.nav.helsearbeidsgiver.refusjon.RefusjonUtfallService
import no.nav.helsearbeidsgiver.sis.StatusISpeilRepository
import no.nav.helsearbeidsgiver.soeknad.SoeknadRepository
import no.nav.helsearbeidsgiver.soeknad.SoeknadService
import no.nav.helsearbeidsgiver.sykmelding.ArbeidsgiverSykmeldingKafka
import no.nav.helsearbeidsgiver.sykmelding.SendSykmeldingAivenKafkaMessage
import no.nav.helsearbeidsgiver.sykmelding.SykmeldingRepository
import no.nav.helsearbeidsgiver.sykmelding.SykmeldingService
import no.nav.helsearbeidsgiver.testcontainer.WithPostgresContainer
import no.nav.helsearbeidsgiver.utils.TestData.API_INNSENDING_MELDING
import no.nav.helsearbeidsgiver.utils.TestData.ARBEIDSGIVER_INITIERT_IM_MOTTATT
import no.nav.helsearbeidsgiver.utils.TestData.AVVIST_INNTEKTSMELDING_MELDING
import no.nav.helsearbeidsgiver.utils.TestData.FORESPOERSEL_BESVART
import no.nav.helsearbeidsgiver.utils.TestData.FORESPOERSEL_LISTE_FOR_PERSON
import no.nav.helsearbeidsgiver.utils.TestData.FORESPOERSEL_MOTTATT
import no.nav.helsearbeidsgiver.utils.TestData.IM_MOTTATT
import no.nav.helsearbeidsgiver.utils.TestData.SIMBA_PAYLOAD
import no.nav.helsearbeidsgiver.utils.TestData.STATUS_I_SPLEIS_MELDING
import no.nav.helsearbeidsgiver.utils.TestData.STATUS_I_SPLEIS_MELDING_MANGLER_EKSTERN_SOKNAD_ID
import no.nav.helsearbeidsgiver.utils.TestData.STATUS_I_SPLEIS_MELDING_STATUS_VENTER
import no.nav.helsearbeidsgiver.utils.TestData.STATUS_I_SPLEIS_MELDING_UTEN_EVENT_NAME
import no.nav.helsearbeidsgiver.utils.TestData.STATUS_I_SPLEIS_VEDTAK_MELDING
import no.nav.helsearbeidsgiver.utils.TestData.SYKEPENGESOEKNAD
import no.nav.helsearbeidsgiver.utils.TestData.SYKMELDING_MOTTATT
import no.nav.helsearbeidsgiver.utils.TestData.TRENGER_FORESPOERSEL
import no.nav.helsearbeidsgiver.utils.buildJournalfoertInntektsmelding
import no.nav.helsearbeidsgiver.utils.json.fromJson
import no.nav.helsearbeidsgiver.utils.json.toJson
import no.nav.helsearbeidsgiver.utils.test.date.april
import no.nav.helsearbeidsgiver.utils.test.date.januar
import no.nav.helsearbeidsgiver.utils.test.date.mars
import no.nav.helsearbeidsgiver.utils.test.date.september
import no.nav.helsearbeidsgiver.utils.test.json.removeJsonWhitespace
import no.nav.helsearbeidsgiver.utils.test.wrapper.genererGyldig
import no.nav.helsearbeidsgiver.utils.wrapper.Fnr
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import java.util.UUID

@WithPostgresContainer
class MeldingTolkerTest {
    private lateinit var db: Database
    private lateinit var repositories: Repositories
    private lateinit var service: Services
    private lateinit var tolkere: Tolkere

    @BeforeAll
    fun setup() {
        db =
            DatabaseConfig(
                System.getProperty("database.url"),
                System.getProperty("database.username"),
                System.getProperty("database.password"),
            ).init()

        repositories =
            Repositories(
                inntektsmeldingRepository = InntektsmeldingRepository(db),
                forespoerselRepository = ForespoerselRepository(db),
                mottakRepository = mockk<MottakRepository>(relaxed = true),
                bakgrunnsjobbRepository = ExposedBakgrunnsjobRepository(db),
                sykmeldingRepository = mockk<SykmeldingRepository>(),
                soeknadRepository = mockk<SoeknadRepository>(),
                statusISpeilRepository = mockk<StatusISpeilRepository>(),
                refusjonUtfallRepository = mockk<RefusjonUtfallRepository>(),
            )

        service =
            Services(
                forespoerselService =
                    ForespoerselService(
                        repositories.forespoerselRepository,
                        dokumentkoblinService = mockk<DokumentkoblingService>(),
                    ),
                inntektsmeldingService = InntektsmeldingService(repositories.inntektsmeldingRepository),
                inntektService = mockk<InntektService>(),
                innsendingService = mockk<InnsendingService>(),
                dokumentkoblingService = mockk<DokumentkoblingService>(),
                sykmeldingService = mockk<SykmeldingService>(relaxed = true),
                pdlService = mockk<PdlService>(),
                soeknadService = mockk<SoeknadService>(),
                helseSjekkService = mockk<HelseSjekkService>(relaxed = true),
                avvistInntektsmeldingService = mockk<AvvistInntektsmeldingService>(),
                refusjonUtfallService = mockk<RefusjonUtfallService>(relaxed = true),
            )

        tolkere = configureTolkere(service, repositories)
    }

    @BeforeEach
    fun clearMocks() {
        clearAllMocks()
    }

    @Test
    fun kunLagreEventerSomMatcher() {
        every { service.dokumentkoblingService.produserForespoerselKobling(any()) } just Runs

        every { service.dokumentkoblingService.produserInntektsmeldingGodkjentKobling(any()) } just Runs
        // Test at kjente payloads ikke kræsjer:
        tolkere.forespoerselTolker.lesMelding(FORESPOERSEL_MOTTATT)

        tolkere.forespoerselTolker.lesMelding(FORESPOERSEL_BESVART)
        tolkere.inntektsmeldingTolker.lesMelding(buildJournalfoertInntektsmelding())
        tolkere.inntektsmeldingTolker.lesMelding(ARBEIDSGIVER_INITIERT_IM_MOTTATT)

        tolkere.inntektsmeldingTolker.lesMelding(IM_MOTTATT)
    }

    @Test
    fun `ugyldig inntektsmelding kaster exception`() {
        assertThrows<SerializationException> {
            tolkere.inntektsmeldingTolker.lesMelding(SIMBA_PAYLOAD)
        }
    }

    @Test
    fun `ignorerer melding FORESPOERSEL_LISTE_FOR_PERSON`() {
        tolkere.forespoerselTolker.lesMelding(FORESPOERSEL_LISTE_FOR_PERSON)
    }

    @Test
    fun `sykmeldingTolker deserialiserer, lagrer og oppretter dialog for gyldig sykmelding`() {
        every { service.sykmeldingService.lagreSykmelding(any(), any(), any()) } returns true
        coEvery { service.pdlService.hentFullPerson(any(), any()) } returns
            FullPerson(
                navn = PersonNavn(fornavn = "Testfrans", mellomnavn = null, etternavn = "Testesen"),
                foedselsdato = LocalDate.now().minusYears(1),
            )

        every { service.dokumentkoblingService.produserSykmeldingKobling(any(), any(), any()) } just Runs

        tolkere.sykmeldingTolker.lesMelding(SYKMELDING_MOTTATT)
        verifySequence {
            service.sykmeldingService.lagreSykmelding(any(), any(), any())

            service.dokumentkoblingService.produserSykmeldingKobling(any(), any(), any())
        }
    }

    @Test
    fun `sykmeldingTolker sorterer sykmeldingsperioder`() {
        val sorterteSykmeldingsperioder =
            listOf(
                26.mars to 8.april,
                9.april to 21.april,
                22.april to 28.april,
            )
        val meldingMedUsorterteSykmeldingsperioder =
            SYKMELDING_MOTTATT
                .fromJson(SendSykmeldingAivenKafkaMessage.serializer())
                .let { message ->
                    message.copy(
                        sykmelding =
                            message.sykmelding.copy(
                                sykmeldingsperioder =
                                    sorterteSykmeldingsperioder
                                        .reversed()
                                        .map { (fom, tom) ->
                                            ArbeidsgiverSykmeldingKafka.SykmeldingsperiodeAGDTO(
                                                fom = fom,
                                                tom = tom,
                                                type =
                                                    ArbeidsgiverSykmeldingKafka.SykmeldingsperiodeAGDTO.PeriodetypeDTO.AKTIVITET_IKKE_MULIG,
                                                reisetilskudd = false,
                                            )
                                        },
                            ),
                    )
                }.toJson(SendSykmeldingAivenKafkaMessage.serializer())
                .toString()

        coEvery { service.pdlService.hentFullPerson(any(), any()) } returns
            FullPerson(
                navn = PersonNavn(fornavn = "Testfrans", mellomnavn = null, etternavn = "Testesen"),
                foedselsdato = 14.september(1981),
            )
        every { service.sykmeldingService.lagreSykmelding(any(), any(), any()) } returns true
        every { service.dokumentkoblingService.produserSykmeldingKobling(any(), any(), any()) } just Runs

        tolkere.sykmeldingTolker.lesMelding(meldingMedUsorterteSykmeldingsperioder)

        verifySequence {
            service.sykmeldingService.lagreSykmelding(
                match { message ->
                    message.sykmelding.sykmeldingsperioder.map { it.fom to it.tom } == sorterteSykmeldingsperioder
                },
                any(),
                any(),
            )

            service.dokumentkoblingService.produserSykmeldingKobling(
                any(),
                match { message ->
                    message.sykmelding.sykmeldingsperioder.map { it.fom to it.tom } == sorterteSykmeldingsperioder
                },
                any(),
            )
        }
    }

    @Test
    fun `sykmeldingTolker tåler at pdl mangler navn`() {
        every { service.sykmeldingService.lagreSykmelding(any(), any(), any()) } returns true
        coEvery { service.pdlService.hentFullPerson(any(), any()) } throws
            FantIkkePersonException(
                fnr = Fnr.genererGyldig().verdi,
                sykmeldingId = UUID.randomUUID(),
            )
        assertDoesNotThrow {
            tolkere.sykmeldingTolker.lesMelding(SYKMELDING_MOTTATT)
        }
        verify(exactly = 0) {
            service.sykmeldingService.lagreSykmelding(any(), any(), any())

            service.dokumentkoblingService.produserSykmeldingKobling(any(), any(), any())
        }
    }

    @Test
    fun `forespoerselTolker håndterer duplikater`() {
        every { service.dokumentkoblingService.produserForespoerselKobling(any()) } just Runs
        assertDoesNotThrow {
            tolkere.forespoerselTolker.lesMelding(FORESPOERSEL_MOTTATT)
            tolkere.forespoerselTolker.lesMelding(FORESPOERSEL_MOTTATT)
        }
    }

    @Test
    fun `trengerForespoersel-meldinger ignoreres uten å lagre til mottak`() {
        tolkere.forespoerselTolker.lesMelding(TRENGER_FORESPOERSEL)
        verify(exactly = 0) { repositories.mottakRepository.opprett(any()) }
    }

    @Test
    fun `SykmeldingTolker lesMelding kaster exception om arbeidsgiver er null`() {
        val mockJsonMedArbeidsgiverNull =
            SYKMELDING_MOTTATT.removeJsonWhitespace().replace(
                """"arbeidsgiver":\{[^}]*}""".toRegex(),
                """"arbeidsgiver":null""",
            )

        assertThrows<SerializationException> {
            tolkere.sykmeldingTolker.lesMelding(mockJsonMedArbeidsgiverNull)
        }
    }

    @Test
    fun `SoeknadTolker lesMelding klarer å deserialisere sykepengesøknad`() {
        every { service.soeknadService.behandleSoeknad(any()) } just Runs
        val soknadJson =
            SYKEPENGESOEKNAD.removeJsonWhitespace()
        tolkere.soeknadTolker.lesMelding(soknadJson)

        verify(exactly = 1) { service.soeknadService.behandleSoeknad(any()) }
    }

    @Test
    fun `SoeknadTolker lesMelding kaster exception om fnr er null`() {
        val mockJsonMedArbeidsgiverNull =
            SYKEPENGESOEKNAD.removeJsonWhitespace().replace(
                regex = Regex(""""fnr":"\d{11}""""),
                replacement = """"fnr":null""",
            )

        assertThrows<SerializationException> {
            tolkere.soeknadTolker.lesMelding(mockJsonMedArbeidsgiverNull)
        }
        verify(exactly = 0) { service.soeknadService.behandleSoeknad(any()) }
    }

    @Test
    fun `StatusISpeilTolker lesMelding klarer å deserialisere Behandlingstatusmelding`() {
        every { repositories.soeknadRepository.oppdaterSoeknaderMedVedtaksperiodeId(any(), any()) } just Runs
        every { repositories.statusISpeilRepository.lagreNyeSoeknaderOgStatuser(any()) } just Runs
        every { service.dokumentkoblingService.produserVedtaksperiodeSoeknadKobling(any(), any()) } just Runs
        val sisMeldingJson =
            STATUS_I_SPLEIS_MELDING.removeJsonWhitespace()
        assertDoesNotThrow {
            tolkere.statusISpeilTolker.lesMelding(sisMeldingJson)
        }
    }

    @Test
    fun `StatusISpeilTolker lesMelding klarer å deserialisere Behandlingstatusmelding uten eventName`() {
        every { repositories.soeknadRepository.oppdaterSoeknaderMedVedtaksperiodeId(any(), any()) } just Runs
        every { repositories.statusISpeilRepository.lagreNyeSoeknaderOgStatuser(any()) } just Runs
        every { service.dokumentkoblingService.produserVedtaksperiodeSoeknadKobling(any(), any()) } just Runs
        val sisMeldingJson =
            STATUS_I_SPLEIS_MELDING_UTEN_EVENT_NAME.removeJsonWhitespace()
        assertDoesNotThrow {
            tolkere.statusISpeilTolker.lesMelding(sisMeldingJson)
        }
    }

    @Test
    fun `StatusISpeilTolker lesMelding ignorerer Behandlingstatusmelding uten eksternSoknadIder`() {
        val sisMeldingJson =
            STATUS_I_SPLEIS_MELDING_MANGLER_EKSTERN_SOKNAD_ID.removeJsonWhitespace()
        assertDoesNotThrow {
            tolkere.statusISpeilTolker.lesMelding(sisMeldingJson)
        }
        verify(exactly = 0) { repositories.soeknadRepository.oppdaterSoeknaderMedVedtaksperiodeId(any(), any()) }
        verify(exactly = 0) { repositories.statusISpeilRepository.lagreNyeSoeknaderOgStatuser(any()) }
    }

    @Test
    fun `StatusISpeilTolker lesMelding ignorerer Behandlingstatusmelding med status venter`() {
        val sisMeldingJson =
            STATUS_I_SPLEIS_MELDING_STATUS_VENTER.removeJsonWhitespace()
        assertDoesNotThrow {
            tolkere.statusISpeilTolker.lesMelding(sisMeldingJson)
        }
        verify(exactly = 0) { repositories.soeknadRepository.oppdaterSoeknaderMedVedtaksperiodeId(any(), any()) }
        verify(exactly = 0) { repositories.statusISpeilRepository.lagreNyeSoeknaderOgStatuser(any()) }
    }

    @Test
    fun `StatusISpeilTolker lesMelding ignorerer vedtak_fattet`() {
        val sisVedtakMeldingJson =
            STATUS_I_SPLEIS_VEDTAK_MELDING.removeJsonWhitespace()

        assertDoesNotThrow {
            tolkere.statusISpeilTolker.lesMelding(sisVedtakMeldingJson.replace("%%%FNR%%%", Fnr.genererGyldig().toString()))
        }
        verify(exactly = 0) { repositories.soeknadRepository.oppdaterSoeknaderMedVedtaksperiodeId(any(), any()) }
        verify(exactly = 0) { repositories.statusISpeilRepository.lagreNyeSoeknaderOgStatuser(any()) }
    }

    @Test
    fun `StatusISpeilTolker lesMelding feiler ved ukjent melding`() {
        val ugyldigMeldingJson =
            """{ "test":"testing" }"""
        assertThrows<SerializationException> {
            tolkere.statusISpeilTolker.lesMelding(ugyldigMeldingJson)
        }
        verify(exactly = 0) { repositories.soeknadRepository.oppdaterSoeknaderMedVedtaksperiodeId(any(), any()) }
        verify(exactly = 0) { repositories.statusISpeilRepository.lagreNyeSoeknaderOgStatuser(any()) }
    }

    @Test
    fun `AvvistInntektsmeldingTolker deserialiserer AvvistInntektmelding-melding fra Simba`() {
        every { service.avvistInntektsmeldingService.oppdaterInnteksmeldingTilFeilet(any()) } just Runs
        val avvistInntektsmeldingJson =
            AVVIST_INNTEKTSMELDING_MELDING.removeJsonWhitespace()
        assertDoesNotThrow {
            tolkere.avvistInntektsmeldingTolker.lesMelding(avvistInntektsmeldingJson)
        }
        verify(exactly = 1) {
            service.avvistInntektsmeldingService.oppdaterInnteksmeldingTilFeilet(any())
        }
    }

    @Test
    fun `AvvistInntektsmeldingTolker ignorerer api-innsending-meldinger`() {
        every { service.avvistInntektsmeldingService.oppdaterInnteksmeldingTilFeilet(any()) } just Runs
        val avvistInntektsmeldingJson =
            API_INNSENDING_MELDING.removeJsonWhitespace()
        assertDoesNotThrow {
            tolkere.avvistInntektsmeldingTolker.lesMelding(avvistInntektsmeldingJson)
        }
        verify(exactly = 0) {
            service.avvistInntektsmeldingService.oppdaterInnteksmeldingTilFeilet(any())
        }
    }
}
