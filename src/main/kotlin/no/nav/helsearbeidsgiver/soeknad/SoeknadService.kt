package no.nav.helsearbeidsgiver.soeknad

import no.nav.helsearbeidsgiver.dokumentkobling.DokumentkoblingService
import no.nav.helsearbeidsgiver.kafka.soeknad.SykepengeSoeknadKafkaMelding
import no.nav.helsearbeidsgiver.metrikk.MetrikkDokumentType
import no.nav.helsearbeidsgiver.metrikk.tellDokumentBehandlet
import no.nav.helsearbeidsgiver.pdl.PdlService
import no.nav.helsearbeidsgiver.sykmelding.SykmeldingService
import no.nav.helsearbeidsgiver.utils.kapitaliserSykmeldtNavn
import no.nav.helsearbeidsgiver.utils.konverter
import no.nav.helsearbeidsgiver.utils.log.logger
import no.nav.helsearbeidsgiver.utils.log.sikkerLogger
import no.nav.helsearbeidsgiver.utils.whitelistetForArbeidsgiver
import no.nav.helsearbeidsgiver.utils.wrapper.Orgnr
import java.time.LocalDateTime
import java.util.UUID

// Kan fjernes dersom vi sletter gamle søknader helt opp til dette tidspunktet
private val START_TID_FOR_VISNING_ALLE_SOEKNADER = LocalDateTime.of(2026, 9, 21, 12, 0)

class SoeknadService(
    val soeknadRepository: SoeknadRepository,
    val sykmeldingService: SykmeldingService,
    val dokumentkoblingService: DokumentkoblingService,
    val pdlService: PdlService,
) {
    private val logger = logger()

    fun hentSoeknader(filter: SykepengesoeknadFilter): List<Sykepengesoeknad> =
        soeknadRepository
            .hentSoeknader(filter)
            .filter { it.sykepengeSoeknadKafkaMelding.skalSendesTilArbeidsgiver() }
            .map { it.sykepengeSoeknadKafkaMelding.whitelistetForArbeidsgiver().konverter(it.loepenr) }

    fun hentSoeknad(soeknadId: UUID): Sykepengesoeknad? =
        soeknadRepository
            .hentSoeknad(soeknadId)
            ?.takeIf { it.sykepengeSoeknadKafkaMelding.skalSendesTilArbeidsgiver() }
            ?.let { soeknad ->
                soeknad.sykepengeSoeknadKafkaMelding
                    .whitelistetForArbeidsgiver()
                    .konverter(soeknad.loepenr)
            }

    fun tilSoeknadForPdf(soeknad: Sykepengesoeknad): SykepengesoeknadForPDF {
        if (soeknad.sykmeldingId == null) {
            return SykepengesoeknadForPDF(soeknad, null)
        }
        val sykmelding = sykmeldingService.hentSykmelding(soeknad.sykmeldingId)
        if (sykmelding == null) {
            return SykepengesoeknadForPDF(soeknad, null)
        }
        val navn = sykmelding.kapitaliserSykmeldtNavn().sykmeldt.navn
        return SykepengesoeknadForPDF(soeknad, navn)
    }

    fun behandleSoeknad(soeknad: SykepengeSoeknadKafkaMelding) {
        if (!soeknad.skalLagres()) {
            logger.info("Søknad med id ${soeknad.id} ignoreres fordi den ikke skal lagres eller sendes til arbeidsgiver.")
            return
        }
        try {
            val validertSoeknad = soeknad.validerPaakrevdeFelter()
            val eksisterendeSoeknad = soeknadRepository.hentSoeknad(soeknad.id)
            if (eksisterendeSoeknad != null) {
                if (soeknad.skalErstattEksisterende(eksisterendeSoeknad)) {
                    soeknadRepository.erstattSoeknad(validertSoeknad)
                    logger.info("Erstattet søknad med id: ${soeknad.id} fordi sendtArbeidsgiver er oppdatert.")
                } else {
                    logger.info("Søknad med id ${soeknad.id} er allerede lagret.")
                }
            } else {
                soeknadRepository.lagreSoeknad(validertSoeknad)
                logger.info("Lagret søknad med id: ${soeknad.id}")
                sikkerLogger().info("Lagret søknad med id: ${soeknad.id}")
            }

            if (soeknad.skalSendesTilArbeidsgiver()) {
                slaaOppOgSendTilhoerendeSykmeldingTilDialog(validertSoeknad)

                dokumentkoblingService.produserSykepengesoeknadKobling(
                    soeknadId = validertSoeknad.soeknadId,
                    sykmeldingId = validertSoeknad.sykmeldingId,
                    orgnr = Orgnr(validertSoeknad.orgnr),
                    korrigerer = soeknad.korrigerer,
                )
            } else {
                logger.info(
                    "Sendte _ikke_ søknad med søknadId: ${validertSoeknad.soeknadId} og sykmeldingId: ${validertSoeknad.soeknadId} " +
                        "videre til hag-dialog fordi den ikke skal sendes til arbeidsgiver.",
                )
            }
            tellDokumentBehandlet(MetrikkDokumentType.SYKEPENGESOEKNAD)
        } catch (e: IllegalArgumentException) {
            "Ignorerer sykepengesøknad med id ${soeknad.id} fordi søknaden mangler et påkrevd felt.".also {
                logger.warn(it)
                sikkerLogger().warn(it, e)
            }
        }
    }

    // Vi mangler noen sykmeldinger i dialog-appen, for disse tilfellene får vi ikke sendt ut søknad.
    // WORKAROUND: Send sykmelding også, hvis vi har fått den! Kan sikkert fjernes 01.01.2027, eller enda tidligere
    private fun slaaOppOgSendTilhoerendeSykmeldingTilDialog(validertSoeknad: LagreSoeknad) {
        try {
            val sykmeldingMedOrginalMelding = sykmeldingService.hentInternSykmelding(validertSoeknad.sykmeldingId)

            sykmeldingMedOrginalMelding?.let {
                val fullPerson = pdlService.hentFullPerson(validertSoeknad.fnr, validertSoeknad.sykmeldingId)
                dokumentkoblingService.produserSykmeldingKobling(
                    sykmeldingId = validertSoeknad.sykmeldingId,
                    sykmeldingMessage = sykmeldingMedOrginalMelding.sendSykmeldingAivenKafkaMessage,
                    fullPerson = fullPerson,
                )
            }
        } catch (e: Exception) {
            sikkerLogger().warn("Klarte ikke å slå opp sykmeldingdata for sykmelding: ${validertSoeknad.sykmeldingId}", e)
            // Ikke sikkert at vi har mottatt sykmeldingen enda, og PDL-oppslaget kan feile
            // - ikke veldig kritisk, så bare logger det og går videre uten å sende sykmelding i disse tilfellene.
        }
    }

    private fun SykepengeSoeknadKafkaMelding.skalLagres(): Boolean =
        (
            erArbeidstakerSoeknad() ||
                erArbeidstakerMedGradertReiseTilskudd() ||
                erArbeidstakerMedBehandlingsdager()

        ) &&
            !erEttersendtTilNAV() &&
            this.status == SykepengeSoeknadKafkaMelding.SoknadsstatusDTO.SENDT

    // ALLE nye søknader skal sendes og vises, men vi kan ikke plutselig begynne å returnere gamle (de er ikke distribuert)
    private fun SykepengeSoeknadKafkaMelding.skalSendesTilArbeidsgiver(): Boolean =
        (
            this.sendtNav != null &&
                this.sendtNav > START_TID_FOR_VISNING_ALLE_SOEKNADER
        ) ||
            this.sendtArbeidsgiver != null

    private fun SykepengeSoeknadKafkaMelding.validerPaakrevdeFelter(): LagreSoeknad =
        LagreSoeknad(
            soeknadId = id,
            sykmeldingId = requireNotNull(sykmeldingId) { "SykmeldingId kan ikke være null" },
            fnr = fnr,
            orgnr = requireNotNull(arbeidsgiver?.orgnummer) { "Orgnummer kan ikke være null" },
            sykepengesoeknad = this,
        )

    private fun SykepengeSoeknadKafkaMelding.erArbeidstakerSoeknad(): Boolean =
        this.type == SykepengeSoeknadKafkaMelding.SoknadstypeDTO.ARBEIDSTAKERE

    private fun SykepengeSoeknadKafkaMelding.erArbeidstakerMedGradertReiseTilskudd(): Boolean =
        this.arbeidssituasjon == SykepengeSoeknadKafkaMelding.ArbeidssituasjonDTO.ARBEIDSTAKER &&
            this.type == SykepengeSoeknadKafkaMelding.SoknadstypeDTO.GRADERT_REISETILSKUDD

    private fun SykepengeSoeknadKafkaMelding.erArbeidstakerMedBehandlingsdager(): Boolean =
        this.arbeidssituasjon == SykepengeSoeknadKafkaMelding.ArbeidssituasjonDTO.ARBEIDSTAKER &&
            this.type == SykepengeSoeknadKafkaMelding.SoknadstypeDTO.BEHANDLINGSDAGER

    private fun SykepengeSoeknadKafkaMelding.skalErstattEksisterende(eksisterende: SykepengeSoeknadDto): Boolean =
        this.sendtArbeidsgiver != null && eksisterende.sykepengeSoeknadKafkaMelding.sendtArbeidsgiver == null

    private fun SykepengeSoeknadKafkaMelding.erEttersendtTilNAV() = sendtNav != null && sendtArbeidsgiver?.isBefore(sendtNav) ?: false
}
