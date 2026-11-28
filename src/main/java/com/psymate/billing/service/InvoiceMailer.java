package com.psymate.billing.service;

import com.psymate.billing.model.BillingException;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.UnsupportedEncodingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

/**
 * Envoi d'une facture ou d'un avoir par e-mail (M15-11, G Q94), propre à la facturation, par le
 * SMTP configuré ({@code JavaMailSender} ; Mailpit en local) et rien d'autre. Expéditeur :
 * l'adresse technique de l'application ({@code app.mail.from}), nom affiché « {praticien} via
 * PsyMate » ; {@code Reply-To} : l'e-mail affiché du praticien (absent s'il n'y en a pas) ; corps :
 * le texte validé par le praticien, en texte brut, tel quel ; pièce jointe : le PDF rangé. Aucun
 * autre contenu : ni signature, ni lien, ni suivi.
 *
 * <p>Un échec du serveur d'envoi devient 503 EMAIL_NOT_SENT ; le journal ne porte que la classe de
 * l'erreur, jamais une adresse, un nom ou un montant (G Q95).
 */
@Component
class InvoiceMailer {

  private static final Logger LOG = LoggerFactory.getLogger(InvoiceMailer.class);

  /**
   * Message à envoyer, déjà validé.
   *
   * @param replyTo e-mail affiché du praticien, null pour ne pas poser de {@code Reply-To}
   * @param practitionerName nom du praticien, pour le nom affiché de l'expéditeur
   */
  record InvoiceMail(
      String to,
      String replyTo,
      String practitionerName,
      String subject,
      String body,
      String filename,
      byte[] pdf) {}

  private final JavaMailSender sender;
  private final String from;
  private final String appName;

  InvoiceMailer(
      JavaMailSender sender,
      @Value("${app.mail.from}") String from,
      @Value("${app.name}") String appName) {
    this.sender = sender;
    this.from = from;
    this.appName = appName;
  }

  /** Nom affiché de l'expéditeur : « {praticien} via PsyMate », ou le nom de l'application seul. */
  String senderName(String practitionerName) {
    String name = singleLine(practitionerName);
    return name.isEmpty() ? appName : name + " via " + appName;
  }

  /** Envoie le message ; 503 EMAIL_NOT_SENT si le serveur d'envoi le refuse ou ne répond pas. */
  void send(InvoiceMail m) {
    try {
      MimeMessage mime = sender.createMimeMessage();
      MimeMessageHelper helper =
          new MimeMessageHelper(mime, MimeMessageHelper.MULTIPART_MODE_MIXED, "UTF-8");
      helper.setFrom(from, senderName(m.practitionerName()));
      helper.setTo(m.to());
      if (m.replyTo() != null) {
        helper.setReplyTo(m.replyTo());
      }
      helper.setSubject(m.subject());
      helper.setText(m.body(), false);
      helper.addAttachment(m.filename(), new ByteArrayResource(m.pdf()), "application/pdf");
      sender.send(mime);
    } catch (MessagingException | UnsupportedEncodingException | MailException e) {
      // Ni adresse, ni objet, ni contenu : seule la classe de l'erreur (G Q95).
      LOG.warn("Invoice e-mail not sent: {}", e.getClass().getName());
      throw BillingException.emailNotSent();
    }
  }

  /** Une valeur saisie ne doit jamais pouvoir injecter un en-tête : contrôles retirés. */
  static String singleLine(String value) {
    return value == null ? "" : value.replaceAll("[\\p{Cntrl}]+", " ").strip();
  }
}
