package com.pubburi.pub.controller.rest;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pubburi.pub.controller.api.ApiError;
import com.pubburi.pub.controller.api.ApiResponse;
import com.pubburi.pub.controller.api.PageCriteria;
import com.pubburi.pub.controller.api.PageResponse;
import com.pubburi.pub.controller.auth.AccessGuard;
import com.pubburi.pub.controller.auth.SessionUser;
import com.pubburi.pub.controller.request.AdminUserRequest;
import com.pubburi.pub.controller.request.JoinUserRequest;
import com.pubburi.pub.controller.request.LoginRequest;
import com.pubburi.pub.controller.request.SelfProfileRequest;
import com.pubburi.pub.controller.request.SelfPasswordRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import com.pubburi.pub.controller.response.IdAvailableResponse;
import com.pubburi.pub.controller.response.OrderResponse;
import com.pubburi.pub.controller.response.ProfileResponse;
import com.pubburi.pub.controller.response.ResponseMapper;
import com.pubburi.pub.controller.response.UserResponse;
import com.pubburi.pub.model.dto.User;
import com.pubburi.pub.model.dto.UserUpdate;
import com.pubburi.pub.model.dto.UserUpdateResult;
import com.pubburi.pub.model.service.GradeService;
import com.pubburi.pub.model.service.OrderService;
import com.pubburi.pub.model.service.UserService;

import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api")
public class UserRestController {

	private final UserService userService;
	private final OrderService orderService;
	private final AccessGuard accessGuard;
	private final GradeService gradeService;

	public UserRestController(UserService userService, OrderService orderService, AccessGuard accessGuard,
			GradeService gradeService) {
		this.userService = userService;
		this.orderService = orderService;
		this.accessGuard = accessGuard;
		this.gradeService = gradeService;
	}

	@PostMapping("/auth/login")
	public ResponseEntity<ApiResponse<UserResponse>> login(@Valid @RequestBody LoginRequest request,
			HttpSession session) {
		User loginUser = new User();
		loginUser.setId(request.id());
		loginUser.setPass(request.pass());
		User user = userService.login(loginUser);
		if (user == null) {
			throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
		}
		accessGuard.establishSession(session, user);
		return ResponseEntity.ok(ApiResponse.ok(ResponseMapper.user(user)));
	}

	@PostMapping("/auth/logout")
	public ResponseEntity<ApiResponse<Void>> logout(HttpSession session) {
		synchronized (session) {
			session.invalidate();
		}
		return ResponseEntity.ok(ApiResponse.message(null, "logged out"));
	}

	@GetMapping("/auth/me")
	public ResponseEntity<ApiResponse<UserResponse>> me(HttpSession session) {
		SessionUser user = accessGuard.requireLogin(session);
		UserResponse response = new UserResponse(user.id(), user.name(), user.stamps(), user.role(), user.admin());
		return ResponseEntity.ok(ApiResponse.ok(response));
	}

	@PostMapping("/users")
	public ResponseEntity<ApiResponse<Boolean>> joinUser(@Valid @RequestBody JoinUserRequest request) {
		User user = new User();
		user.setId(request.id());
		user.setName(request.name());
		user.setPass(request.pass());
		user.setRole("USER");
		int result = userService.addUser(user);
		if (result <= 0) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "User could not be created");
		}
		return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.message(true, "created"));
	}

	@GetMapping("/users/id-available")
	public ResponseEntity<ApiResponse<IdAvailableResponse>> isAvailable(@RequestParam String id) {
		if (!JoinUserRequest.hasSlashFreeId(id)) {
			ApiError error = new ApiError("VALIDATION_FAILED", "Invalid request", Map.of("id", JoinUserRequest.SLASH_NOT_ALLOWED));
			return ResponseEntity.badRequest().body(new ApiResponse<>(null, null, error));
		}
		return ResponseEntity.ok(ApiResponse.ok(new IdAvailableResponse(!userService.isUsedId(id))));
	}

	@GetMapping("/users/{id}/profile")
	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public ResponseEntity<ApiResponse<ProfileResponse>> profile(@PathVariable String id, HttpSession session) {
		accessGuard.requireSelfOrAdmin(session, id);
		User user = userService.getUserById(id);
		if (user == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
		}
		List<OrderResponse> orders = orderService.getOrdersByUserId(id, PageCriteria.of(1, 10, 10)).items().stream()
				.map(ResponseMapper::order).toList();
		ProfileResponse profile = new ProfileResponse(ResponseMapper.user(user), orders,
				gradeService.gradeFor(user.getStamps()));
		return ResponseEntity.ok(ApiResponse.ok(profile));
	}

	@PutMapping("/users/me/profile")
	@Operation(summary = "Change only the current account name", description = "Session account only; exact name string, no query or extra body fields. Does not change credentials, role or stamps.")
	public ResponseEntity<ApiResponse<Boolean>> updateOwnProfile(@Valid @RequestBody SelfProfileRequest request,
			@Parameter(hidden = true) @RequestParam Map<String, String> query, HttpSession session) {
		SessionUser owner = accessGuard.requireLogin(session);
		requireNoQuery(query);
		if (!userService.modifyOwnProfile(owner.id(), owner.authEpoch(), request.name())) {
			throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Login required");
		}
		return ResponseEntity.ok(ApiResponse.ok(true));
	}

	@PutMapping("/users/me/password")
	@Operation(summary = "Change only the current account password", description = "Literal passwords, no query or extra body fields. Incorrect current password is 403 and keeps the session. Success retains only this unchanged session identity and revokes other old sessions.")
	public ResponseEntity<ApiResponse<Boolean>> updateOwnPassword(@Valid @RequestBody SelfPasswordRequest request,
			@Parameter(hidden = true) @RequestParam Map<String, String> query, HttpSession session) {
		SessionUser owner = accessGuard.requireLogin(session);
		requireNoQuery(query);
		UserUpdateResult updated;
		try {
			updated = userService.modifyOwnPassword(owner.id(), owner.authEpoch(), request.currentPassword(), request.newPassword());
		} catch (UserService.CurrentPasswordMismatchException wrongPassword) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Current password does not match");
		}
		if (updated == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Login required");
		accessGuard.refreshAfterCredentialChange(session, owner, updated);
		return ResponseEntity.ok(ApiResponse.ok(true));
	}

	private void requireNoQuery(Map<String, String> query) {
		if (!query.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Query parameters are not supported");
	}

	@GetMapping("/admin/users")
	public ResponseEntity<ApiResponse<PageResponse<UserResponse>>> users(@RequestParam(required = false) Integer page,
			@RequestParam(required = false) Integer size, HttpSession session) {
		accessGuard.requireAdmin(session);
		PageResponse<UserResponse> users = userService.getUserPage(PageCriteria.of(page, size, 20))
				.map(ResponseMapper::user);
		return ResponseEntity.ok(ApiResponse.ok(users));
	}

	@PutMapping("/admin/users/{id}")
	public ResponseEntity<ApiResponse<Boolean>> updateUser(@PathVariable String id,
			@Valid @RequestBody AdminUserRequest request, HttpSession session) {
		SessionUser admin = accessGuard.requireAdmin(session);
		if (admin.id().equals(id) && request.role() != null && !"ADMIN".equals(request.role())) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Current admin role cannot be removed");
		}
		UserUpdate changes = new UserUpdate(request.name(), request.pass(), request.stamps(), request.role());
		UserUpdateResult updated = userService.modifyUser(id, changes);
		if (updated == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
		}
		if (admin.id().equals(id)) {
			accessGuard.refreshAfterCredentialChange(session, admin, updated);
		}
		return ResponseEntity.ok(ApiResponse.ok(true));
	}

	@DeleteMapping("/admin/users/{id}")
	public ResponseEntity<ApiResponse<Boolean>> deleteUser(@PathVariable String id, HttpSession session) {
		SessionUser admin = accessGuard.requireAdmin(session);
		if (admin.id().equals(id)) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Current admin account cannot be deleted");
		}
		if (userService.removeUser(id) <= 0) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
		}
		return ResponseEntity.ok(ApiResponse.ok(true));
	}

}
