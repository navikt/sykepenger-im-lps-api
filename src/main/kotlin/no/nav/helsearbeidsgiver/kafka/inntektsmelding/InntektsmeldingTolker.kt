package no.nav.helsearbeidsgiver.kafka.inntektsmelding

import no.nav.helsearbeidsgiver.config.Services
import no.nav.helsearbeidsgiver.domene.inntektsmelding.v1.Inntektsmelding
import no.nav.helsearbeidsgiver.domene.inntektsmelding.v1.JournalfoertInntektsmelding
import no.nav.helsearbeidsgiver.innsending.InnsendingStatus
import no.nav.helsearbeidsgiver.kafka.MeldingTolker
import no.nav.helsearbeidsgiver.metrikk.MetrikkDokumentType
import no.nav.helsearbeidsgiver.metrikk.tellDokumentBehandlet
import no.nav.helsearbeidsgiver.mottak.ExposedMottak
import no.nav.helsearbeidsgiver.mottak.MottakRepository
import no.nav.helsearbeidsgiver.utils.jsonMapper
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory

class InntektsmeldingTolker(
    private val mottakRepository: MottakRepository,
    private val services: Services,
) : MeldingTolker {
    private val sikkerLogger = LoggerFactory.getLogger("tjenestekall")

    override fun lesMelding(melding: String) {
        sikkerLogger.info("Mottatt IM: $melding")
        val obj =
            try {
                parseRecord(melding)
            } catch (e: Exception) {
                sikkerLogger.error("Ugyldig inntektsmeldingformat!", e)
                throw e // ikke gå videre ved feil
            }
        transaction {
            try {
                if (innsendtFraNavPortal(obj.inntektsmelding.type)) {
                    // TODO ^: flytt denne sjekken inn i Service - kan evt bare matche på innsendingID i basen???
                    sikkerLogger.info("Mottok im sendt fra NAV PORTAL - lagrer")
                    services.inntektsmeldingService.opprettInntektsmelding(obj.inntektsmelding)
                } else {
                    sikkerLogger.info("Mottok im sendt fra LPS - oppdaterer status")
                    services.inntektsmeldingService.oppdaterStatus(obj.inntektsmelding, InnsendingStatus.GODKJENT)
                }
                mottakRepository.opprett(ExposedMottak(melding))
                services.dokumentkoblingService.produserInntektsmeldingGodkjentKobling(obj.inntektsmelding)
            } catch (e: Exception) {
                rollback()
                sikkerLogger.error("Klarte ikke å lagre i database!", e)
                throw e // sørg for at kafka-offset ikke commites dersom vi ikke lagrer i db
            }
        }
        tellDokumentBehandlet(MetrikkDokumentType.INNTEKTSMELDING)
    }

    private fun innsendtFraNavPortal(type: Inntektsmelding.Type): Boolean =
        when (type) {
            is Inntektsmelding.Type.Forespurt,
            is Inntektsmelding.Type.Selvbestemt,
            is Inntektsmelding.Type.Fisker,
            is Inntektsmelding.Type.UtenArbeidsforhold,
            is Inntektsmelding.Type.Behandlingsdager,
            -> true

            is Inntektsmelding.Type.ForespurtEkstern -> false
        }

    private fun parseRecord(record: String): JournalfoertInntektsmelding = jsonMapper.decodeFromString<JournalfoertInntektsmelding>(record)
}
