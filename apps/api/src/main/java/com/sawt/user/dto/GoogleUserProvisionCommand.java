package com.sawt.user.dto;

/**
 * Command payload for finding or provisioning a Google-authenticated user account.
 *
 * @param googleSub verified Google OIDC {@code sub} claim
 * @param email verified Google email address
 * @param firstName optional given name from Google profile
 * @param lastName optional family name from Google profile
 * @param pictureUrl optional HTTPS profile picture URL from Google
 */
public record GoogleUserProvisionCommand(
        String googleSub,
        String email,
        String firstName,
        String lastName,
        String pictureUrl
) {}
