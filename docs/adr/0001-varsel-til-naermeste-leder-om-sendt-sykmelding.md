# ADR 0001: Dine sykmeldte bestiller varsel til nærmeste leder gjennom Budstikka

Team sykmelding legger ned `narmesteleder-varsel`. Vi legger sendingsregelen i `dinesykmeldte-backend`, som allerede behandler sykmeldingen den ansatte sender til arbeidsgiveren. `esyfo-narmesteleder` skal fortsatt eie lederregisteret, ikke avgjøre når lederen skal varsles.

Vi velger Budstikka fremfor å videreføre ren e-post via doknotifikasjon. Budstikka slår opp leder og kontaktinformasjon. Lederen får også en beskjed på Min side – arbeidsgiver. Budstikka samler beskjedene om sykmeldinger for samme lederkobling i én sak hos Fager, ikke én sak per sykmelding.

## Beslutning

**Én avgrenset modul.** Vi følger [kapabilitetsmodellen i esyfo-narmesteleder][modul]: sendingsregelen er en ren funksjon i `domain`, og lagring og publisering har hver sin use case i `application`. Modulen eier publiseringsporten. Budstikka-adapteren og repository-adapteren ligger i `infrastructure`. Sistnevnte eier transaksjonene og bruker Exposed DSL. Vi godtar to databasestiler i appen fremfor å flytte `SykmeldingService` eller skrive om eksisterende JDBC-kode.

**Én kommando per sykmelding, ikke en kopi av sykmeldingen.** Modulen eier en egen outbox-tabell med unik `sykmelding_id`, ikke en generisk kø. Bare den opprinnelige `SENDT`-hendelsen kan opprette en rad, og bare for en aktiv lederkobling for samme fødselsnummer og organisasjonsnummer. Har den ansatte svart at lederen er feil, bestiller vi ikke varsel. En senere svarkorrigering kan kansellere et ventende varsel, men aldri opprette et. Kommandoens identitet og opprinnelige `event.timestamp` ligger fast; bare behandlingsdata som status (`READY`, `CLAIMED`, `SENT` eller `CANCELLED`) kan endres. Raden inneholder verken fødselsnummer, organisasjonsnummer eller sykmeldingsinnhold.

**Lagre før Kafka-offseten flyttes.** `SykmeldingService` kaller use casen etter de eksisterende skrivingene. Varselraden får en egen transaksjon. Consumeren committer offseten først etter ferdig behandling, inkludert eventuell lagring eller kansellering. Ved avbrudd mellom skrivingene kan meldingen dermed leses på nytt uten at varselet går tapt eller får to rader.

**Fordel publiseringen mellom poddene.** Vi bruker [kommandomønsteret fra oppfølgingsplan][kommando] og claim med lease fra [esyfo-narmesteleder][claim] og [Budstikka][budstikka-claim], ikke én valgt lederpod. Hver pod reserverer arbeid med `FOR UPDATE SKIP LOCKED` og committer før nettverkskallet. Før publisering sjekker den claimet, alderen fra opprinnelig `SENDT` og om sykmeldingen og lederkoblingen fortsatt gir grunnlag for varsel. Resultatet skrives bare hvis status og `claim_token` fortsatt stemmer. Tokenet beskytter raden, ikke et Kafka-kall som allerede har startet. Derfor bruker alle forsøk radens UUID som `EventId`, slik at Budstikka kan deduplisere. `SENT` betyr at Kafka-brokeren har kvittert, ikke at lederen har fått beskjeden eller e-posten.

## Før produksjon

Vi bygger først med dagens regel: ett varsel med e-post per kvalifisert sykmelding, også ved forlengelse. Aldersgrensen er foreløpig 72 timer og må være kortere enn oppbevaringstiden for ferdige rader. Frem til overtakelsen kjører bare beslutningen og metrikkene i prod. Vi kan bygge og teste mot modulens port uten å starte workeren eller velge merkelapp.

PO skal bekrefte sendingsregel, aldersgrense og tekster. [Budstikka-integrasjonen][kontrakt] venter på at vi avklarer merkelappen med HAG og Fager. Et eventuelt overordnet tema i saksfilteret er ikke en del av integrasjonen. Hvem som kan motta et køet varsel ved lederskifte, og om manglende e-post også skal stoppe beskjeden, er [åpne produktvalg][prod]. Gammel og ny avsender deler ikke dedupliseringsnøkkel; teamene må derfor avtale og øve på hvem som eier hver hendelse ved overtakelse og rollback.

Beslutningsgrunnlag: [#829], [navikt/team-esyfo#365][produkt].

[modul]: https://github.com/navikt/esyfo-narmesteleder/blob/d2a7e828/docs/adr/ADR-0002-organiser-backend-som-en-kapabilitetsbasert-modulaer-monolitt.md
[kommando]: https://github.com/navikt/syfo-oppfolgingsplan-backend/blob/9f09e8e/docs/adr/0001-generisk-outbox.md
[claim]: https://github.com/navikt/esyfo-narmesteleder/blob/d2a7e828/docs/adr/ADR-0003-planlagt-bakgrunnsarbeid-bruker-claim-med-lease.md
[budstikka-claim]: https://github.com/navikt/syfo-budstikka/blob/main/docs/adr/0004-konkurrerende-konsumenter-claim-med-lease.md
[kontrakt]: https://github.com/navikt/syfo-budstikka/issues/404
[prod]: https://github.com/navikt/dinesykmeldte-backend/issues/835
[#829]: https://github.com/navikt/dinesykmeldte-backend/issues/829
[produkt]: https://github.com/navikt/team-esyfo/issues/365
