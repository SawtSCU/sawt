package com.sawt.common.mail;

import com.sawt.common.notification.NotificationRequested;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Renders localized HTML and plain-text email templates using Thymeleaf.
 * <p>
 * Evaluates template files under classpath {@code templates/mail/} based on the event's requested
 * locale (e.g. {@code ar} or {@code en}), falling back to English ({@code en}) if a localized template
 * does not exist on disk. Also resolves localized email subjects from {@code mail/messages*.properties}.
 */
@Component
class MailTemplateRenderer {

    private static final String FALLBACK_LOCALE = "en";

    private final SpringTemplateEngine templateEngine;
    private final ResourceBundleMessageSource messageSource;

    MailTemplateRenderer() {
        this.templateEngine = createTemplateEngine();
        this.messageSource = createMessageSource();
    }

    /**
     * Renders a notification event into a complete {@link MailMessage} with localized subject, HTML, and text bodies.
     *
     * @param event the requested notification containing recipient, type, locale, and template parameter map
     * @return fully rendered {@link MailMessage} ready for dispatch
     */
    MailMessage render(NotificationRequested event) {
        String lang = resolveLanguage(event.locale());
        String typeKey = event.type().name().toLowerCase(Locale.ROOT);
        String baseName = "mail/" + typeKey;
        // Fallback to default English template if the requested language template is absent
        String effectiveLang = templateExists(baseName + "_" + lang + ".html") ? lang : FALLBACK_LOCALE;
        Locale effectiveLocale = Locale.forLanguageTag(effectiveLang);

        Context context = new Context(effectiveLocale);
        event.params().forEach(context::setVariable);

        String htmlBody = templateEngine.process(baseName + "_" + effectiveLang + ".html", context);
        String textBody = templateEngine.process(baseName + "_" + effectiveLang + ".txt", context);

        String subjectKey = "mail." + typeKey + ".subject";
        String subject = messageSource.getMessage(
                subjectKey,
                null,
                "Sawt Notification",
                effectiveLocale
        );

        return new MailMessage(event.to(), subject, htmlBody, textBody);
    }

    /**
     * Extracts and normalizes the language code from a BCP 47 language tag or locale string.
     */
    private static String resolveLanguage(String rawLocale) {
        if (rawLocale == null || rawLocale.isBlank()) {
            return FALLBACK_LOCALE;
        }
        String language = Locale.forLanguageTag(rawLocale).getLanguage();
        return (language == null || language.isBlank()) ? FALLBACK_LOCALE : language.toLowerCase(Locale.ROOT);
    }

    /**
     * Verifies whether a given template file exists on the classpath before attempting to render it.
     */
    private static boolean templateExists(String relativePath) {
        return new ClassPathResource("templates/" + relativePath).exists();
    }

    /**
     * Configures the Thymeleaf template engine with dedicated resolvers for HTML and TEXT modes.
     */
    private static SpringTemplateEngine createTemplateEngine() {
        ClassLoaderTemplateResolver htmlResolver = new ClassLoaderTemplateResolver();
        htmlResolver.setPrefix("templates/");
        htmlResolver.setResolvablePatterns(Set.of("mail/*.html"));
        htmlResolver.setTemplateMode(TemplateMode.HTML);
        htmlResolver.setCharacterEncoding(StandardCharsets.UTF_8.name());
        htmlResolver.setCacheable(true);
        htmlResolver.setOrder(1);

        ClassLoaderTemplateResolver textResolver = new ClassLoaderTemplateResolver();
        textResolver.setPrefix("templates/");
        textResolver.setResolvablePatterns(Set.of("mail/*.txt"));
        textResolver.setTemplateMode(TemplateMode.TEXT);
        textResolver.setCharacterEncoding(StandardCharsets.UTF_8.name());
        textResolver.setCacheable(true);
        textResolver.setOrder(2);

        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.addTemplateResolver(htmlResolver);
        engine.addTemplateResolver(textResolver);
        return engine;
    }

    /**
     * Configures the message source for localized email subject lines.
     */
    private static ResourceBundleMessageSource createMessageSource() {
        ResourceBundleMessageSource source = new ResourceBundleMessageSource();
        source.setBasename("mail/messages");
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        return source;
    }
}
