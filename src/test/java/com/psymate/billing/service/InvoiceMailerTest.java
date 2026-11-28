package com.psymate.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psymate.billing.model.BillingException;
import java.net.ServerSocket;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/**
 * Expéditeur d'un e-mail de facture (M15-11, G Q94) et échec du serveur d'envoi (503
 * EMAIL_NOT_SENT) : un port local fermé tient lieu de serveur indisponible, sans appel externe.
 */
class InvoiceMailerTest {

  @Test
  void theSenderNameIsThePractitionerViaPsyMate() {
    InvoiceMailer mailer =
        new InvoiceMailer(new JavaMailSenderImpl(), "app@example.test", "PsyMate");
    assertThat(mailer.senderName("Claire Moreau")).isEqualTo("Claire Moreau via PsyMate");
    assertThat(mailer.senderName("Claire\r\nBcc: x@example.test"))
        .isEqualTo("Claire Bcc: x@example.test via PsyMate");
    assertThat(mailer.senderName(null)).isEqualTo("PsyMate");
    assertThat(mailer.senderName("  ")).isEqualTo("PsyMate");
  }

  @Test
  void anUnreachableMailServerGivesEmailNotSent() throws Exception {
    int closedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    JavaMailSenderImpl sender = new JavaMailSenderImpl();
    sender.setHost("127.0.0.1");
    sender.setPort(closedPort);
    sender.getJavaMailProperties().put("mail.smtp.connectiontimeout", "2000");
    sender.getJavaMailProperties().put("mail.smtp.timeout", "2000");
    InvoiceMailer mailer = new InvoiceMailer(sender, "app@example.test", "PsyMate");
    assertThatThrownBy(
            () ->
                mailer.send(
                    new InvoiceMailer.InvoiceMail(
                        "lea@example.test",
                        "claire@example.test",
                        "Claire Moreau",
                        "Facture F-2026-0001",
                        "Bonjour",
                        "F-2026-0001.pdf",
                        new byte[] {'%', 'P', 'D', 'F'})))
        .isInstanceOf(BillingException.class)
        .satisfies(
            e -> {
              assertThat(((BillingException) e).code()).isEqualTo("EMAIL_NOT_SENT");
              assertThat(((BillingException) e).status().value()).isEqualTo(503);
            });
  }
}
