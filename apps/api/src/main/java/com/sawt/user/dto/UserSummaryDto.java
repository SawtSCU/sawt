package com.sawt.user.dto;

import java.util.UUID;

/**
 * Summary view of a user's core identity, display name, avatar, and onboarding status.
 *
 * @param id user unique identifier
 * @param firstName user's given name
 * @param lastName user's family name
 * @param email user's email address
 * @param pictureUrl user's profile image or generated avatar URL
 * @param setupStatus current step in the onboarding progression sequence
 */
public record UserSummaryDto(
        UUID id,
        String firstName,
        String lastName,
        String email,
        String pictureUrl,
        SetupStep setupStatus
) {}
