package com.fss.backend.content.banner;

import com.fss.backend.common.ErrorCode;
import com.fss.backend.common.PageResult;
import com.fss.backend.file.FileReferenceService;
import com.fss.backend.shared.ecommerce.EcommerceSupport;
import com.fss.backend.shared.ordering.PositionRequest;
import com.fss.backend.shared.ordering.PositionResult;
import com.fss.backend.shared.ordering.SortOrderService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Service
public class BannerService {
    private final BannerRepository repository;
    private final EcommerceSupport support;
    private final FileReferenceService fileReferenceService;
    private final SortOrderService sortOrders;

    public BannerService(BannerRepository repository, EcommerceSupport support, FileReferenceService fileReferenceService,
                         SortOrderService sortOrders) {
        this.repository = repository;
        this.support = support;
        this.fileReferenceService = fileReferenceService;
        this.sortOrders = sortOrders;
    }

    public PageResult<LandingBanner> listPublicBanners(int page, int limit) {
        int safeLimit = support.safeLimit(limit);
        List<LandingBanner> items = repository.listBanners(true, null, safeLimit, support.offset(page, safeLimit))
                .stream().map(this::withBannerUrl).toList();
        return support.pageResult(items, page, safeLimit, repository.countBanners(true, null));
    }

    public PageResult<LandingBanner> listAdminBanners(String status, int page, int limit) {
        String normalizedStatus = support.normalizeStatusNullable(status);
        int safeLimit = support.safeLimit(limit);
        List<LandingBanner> items = repository.listBanners(false, normalizedStatus, safeLimit, support.offset(page, safeLimit))
                .stream().map(this::withBannerUrl).toList();
        return support.pageResult(items, page, safeLimit, repository.countBanners(false, normalizedStatus));
    }

    @Transactional
    public UUID createBanner(LandingBannerRequest request) {
        UUID id = UUID.randomUUID();
        support.activateFile(request.fileId());
        support.activateFile(request.mobileFileId());
        repository.insertBanner(id, request.title(), request.subtitle(), support.trimToNull(request.linkUrl()),
                support.trimToNull(request.pdfUrl()), request.fileId(),
                request.mobileFileId(), support.normalizeStatusDefault(request.status(), EcommerceSupport.ACTIVE),
                sortOrders.forCreate(BannerRepository.ORDERING, request.sortOrder()), request.startsAt(), request.endsAt(),
                support.adminId());
        return id;
    }

    @Transactional
    public void updateBanner(UUID id, LandingBannerRequest request) {
        LandingBanner existing = repository.findBannerById(id);
        support.requireFound(existing != null, ErrorCode.BANNER_NOT_FOUND, "Banner not found");
        support.activateFile(request.fileId());
        support.activateFile(request.mobileFileId());
        repository.updateBanner(id, request.title(), request.subtitle(), support.trimToNull(request.linkUrl()),
                support.trimToNull(request.pdfUrl()), request.fileId(),
                request.mobileFileId(), support.normalizeStatusDefault(request.status(), EcommerceSupport.ACTIVE),
                request.sortOrder(), request.startsAt(), request.endsAt(), support.adminId());
        fileReferenceService.releaseFiles(Arrays.asList(existing.fileId(), existing.mobileFileId()));
    }

    public PositionResult moveBanner(UUID id, PositionRequest request) {
        return sortOrders.move(BannerRepository.ORDERING, id, request, ErrorCode.BANNER_NOT_FOUND, "Banner not found");
    }

    @Transactional
    public void deleteBanner(UUID id) {
        LandingBanner existing = repository.findBannerById(id);
        support.requireFound(existing != null, ErrorCode.BANNER_NOT_FOUND, "Banner not found");
        repository.softDeleteBanner(id, support.adminId());
        fileReferenceService.releaseFiles(Arrays.asList(existing.fileId(), existing.mobileFileId()));
    }

    private LandingBanner withBannerUrl(LandingBanner banner) {
        return banner == null ? null : new LandingBanner(banner.id(), banner.title(), banner.subtitle(), banner.linkUrl(),
                banner.pdfUrl(), banner.fileId(), publicUrlOrNull(banner.imageUrl()), banner.mobileFileId(),
                publicUrlOrNull(banner.mobileImageUrl()), banner.status(), banner.sortOrder(), banner.startsAt(),
                banner.endsAt(), banner.createdAt());
    }

    private String publicUrlOrNull(String path) {
        return path == null ? null : support.publicUrl(path);
    }
}
