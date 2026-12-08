package com.smartlb.gateway.admin;

import com.smartlb.gateway.admin.dto.AdminCustomerResponse;
import com.smartlb.gateway.admin.dto.AdminOverviewResponse;
import com.smartlb.gateway.admin.dto.AdminWebsiteResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Read-only, cross-tenant platform views. {@code SecurityConfig} already limits {@code /api/admin/**} to the
 * ADMIN role; {@code @PreAuthorize} keeps that true if the URL rules ever change.
 */
@RestController
@RequestMapping("/api/admin")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AdminController {

    private final AdminService adminService;

    @GetMapping("/overview")
    public AdminOverviewResponse overview() {
        return adminService.overview();
    }

    @GetMapping("/websites")
    public List<AdminWebsiteResponse> websites() {
        return adminService.websites();
    }

    @GetMapping("/customers")
    public List<AdminCustomerResponse> customers() {
        return adminService.customers();
    }
}
