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

@Component
class MailTemplateRenderer {

    private static final String FALLBACK_LOCALE = "en";

    private final SpringTemplateEngine templateEngine;
    private final ResourceBundleMessageSource messageSource;

    MailTemplateRenderer() {
        this.templateEngine = createTemplateEngine();
        this.messageSource = createMessageSource();
    }

    MailMessage render(NotificationRequested event) {
        String lang = resolveLanguage(event.locale());
        String baseName = "mail/" + event.type().name().toLowerCase(Locale.ROOT);
        String effectiveLang = templateExists(baseName + "_" + lang + ".html") ? lang : FALLBACK_LOCALE;

        Context context = new Context(Locale.forLanguageTag(effectiveLang));
        event.params().forEach(context::setVariable);

        String htmlBody = templateEngine.process(baseName + "_" + effectiveLang + ".html", context);
        String textBody = templateEngine.process(baseName + "_" + effectiveLang + ".txt", context);

        String subjectKey = "mail." + event.type().name().toLowerCase(Locale.ROOT) + ".subject";
        String subject = messageSource.getMessage(
                subjectKey,
                null,
                "Sawt Notification",
                Locale.forLanguageTag(effectiveLang)
        );

        return new MailMessage(event.to(), subject, htmlBody, textBody);
    }

    private static String resolveLanguage(String rawLocale) {
        if (rawLocale == null || rawLocale.isBlank()) {
            return FALLBACK_LOCALE;
        }
        String language = Locale.forLanguageTag(rawLocale).getLanguage();
        return (language == null || language.isBlank()) ? FALLBACK_LOCALE : language.toLowerCase(Locale.ROOT);
    }

    private static boolean templateExists(String relativePath) {
        return new ClassPathResource("templates/" + relativePath).exists();
    }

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

    private static ResourceBundleMessageSource createMessageSource() {
        ResourceBundleMessageSource source = new ResourceBundleMessageSource();
        source.setBasename("mail/messages");
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        return source;
    }
}
