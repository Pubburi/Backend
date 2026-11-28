package com.pubburi.pub.controller.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record JoinUserRequest(
		@NotBlank @Size(max = 100)
		@Pattern(regexp = JoinUserRequest.SLASH_FREE_ID, message = JoinUserRequest.SLASH_NOT_ALLOWED) String id,
		@NotBlank @Size(max = 100) String name,
		@NotBlank @Size(min = 4, max = 100) String pass) {
	private static final String SLASH_FREE_ID = "[^/]*";
	public static final String SLASH_NOT_ALLOWED = "ID must not contain a slash";

	public static boolean hasSlashFreeId(String id) {
		return id != null && id.matches(SLASH_FREE_ID);
	}
}
