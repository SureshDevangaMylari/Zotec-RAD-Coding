package com.wl.zotecAgent;

import java.io.File;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.wl.util.AppProperties;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.Multipart;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;

/**
 * Sends mail through the SMTP settings in {@code application.properties}
 * ({@code mail.from}, {@code mail.from-password}, {@code mail.smtp.host}, {@code mail.smtp.port}).
 */
public class EmailSender {

    private static final Logger log = LoggerFactory.getLogger(EmailSender.class);

    /** Matches the BotService call: to, cc, subject, body, no attachments. */
    public static void sendEMail(String[] toEmails, String[] ccEmails, String subject, String body) throws Exception {
	sendEmailWithAttachments(toEmails, ccEmails, subject, body, null);
    }

    public static void sendEmailWithAttachments(String[] toEmails, String[] ccEmails, String subject, String body,
	    File[] attachments) throws Exception {

	String fromEmail = AppProperties.require("mail.from");
	String password = AppProperties.require("mail.from-password");
	String smtpHost = AppProperties.get("mail.smtp.host", "smtp.office365.com");
	String smtpPort = AppProperties.get("mail.smtp.port", "587");

	log.info("Sending email from {} via {}:{}", fromEmail, smtpHost, smtpPort);

	Properties props = new Properties();
	props.put("mail.smtp.host", smtpHost);
	props.put("mail.smtp.port", smtpPort);
	props.put("mail.smtp.auth", "true");
	props.put("mail.smtp.starttls.enable", "true");

	Session session = Session.getInstance(props, new Authenticator() {
	    @Override
	    protected PasswordAuthentication getPasswordAuthentication() {
		return new PasswordAuthentication(fromEmail, password);
	    }
	});

	Message message = new MimeMessage(session);
	message.setFrom(new InternetAddress(fromEmail));

	if (toEmails != null && toEmails.length > 0) {
	    InternetAddress[] toAddresses = new InternetAddress[toEmails.length];
	    for (int i = 0; i < toEmails.length; i++) {
		toAddresses[i] = new InternetAddress(toEmails[i]);
	    }
	    message.setRecipients(Message.RecipientType.TO, toAddresses);
	}

	if (ccEmails != null && ccEmails.length > 0) {
	    InternetAddress[] ccAddresses = new InternetAddress[ccEmails.length];
	    for (int i = 0; i < ccEmails.length; i++) {
		ccAddresses[i] = new InternetAddress(ccEmails[i]);
	    }
	    message.setRecipients(Message.RecipientType.CC, ccAddresses);
	}

	message.setSubject(subject);

	MimeBodyPart textPart = new MimeBodyPart();
	textPart.setText(body == null ? "" : body);

	Multipart multipart = new MimeMultipart();
	multipart.addBodyPart(textPart);

	if (attachments != null && attachments.length > 0) {
	    for (File file : attachments) {
		if (file != null && file.exists()) {
		    MimeBodyPart attachmentPart = new MimeBodyPart();
		    attachmentPart.attachFile(file);
		    multipart.addBodyPart(attachmentPart);
		}
	    }
	}

	message.setContent(multipart);
	Transport.send(message);
	log.info("Email sent successfully");
    }
}
