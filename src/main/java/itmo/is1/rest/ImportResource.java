package itmo.is1.rest;

import itmo.is1.dto.ImportHistoryResponse;
import itmo.is1.dto.ImportOperationResponse;
import itmo.is1.security.Secured;
import itmo.is1.service.ImportService;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RequestScoped
@Secured
@Path("/imports")
@Produces(MediaType.APPLICATION_JSON)
public class ImportResource {

    @Inject
    ImportService service;

    @GET
    public ImportHistoryResponse history(@QueryParam("page") @DefaultValue("0") int page,
                                         @QueryParam("size") @DefaultValue("10") int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), 100);
        List<ImportOperationResponse> items = service.history(safePage, safeSize).stream()
                .map(ImportOperationResponse::of)
                .toList();
        return new ImportHistoryResponse(items, service.historyTotal(), safePage, safeSize,
                service.isCurrentUserAdmin());
    }

    @GET
    @Path("/{id}/file")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    public Response download(@PathParam("id") Integer id) {
        ImportService.Download file = service.download(id);
        String fallback = "import-" + id + ".json";
        String name = file.fileName() == null || file.fileName().isBlank() ? fallback : file.fileName();
        String safeName = name.replaceAll("[\\p{Cntrl}/\\\\]", "_");
        String encodedName = URLEncoder.encode(safeName, StandardCharsets.UTF_8)
                .replace("+", "%20").replace("*", "%2A");
        return Response.ok(file.content(), MediaType.APPLICATION_OCTET_STREAM_TYPE)
                .header("Content-Disposition", "attachment; filename=\"" + fallback + "\"; filename*=UTF-8''" + encodedName)
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }
}
