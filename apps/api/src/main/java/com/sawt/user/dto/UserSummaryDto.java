package com.sawt.user.dto;

import java.util.UUID;

/**
 * Summary view of a user's core identity, display name, and avatar.
 *
 * @param id user unique identifier
 * @param firstName user's given name
 * @param lastName user's family name
 * @param email user's email address
 * @param pictureUrl user's profile image or generated avatar URL
 */
public record UserSummaryDto(
        UUID id,
        String firstName,
        String lastName,
        String email,
        String pictureUrl
) {}
