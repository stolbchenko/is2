package itmo.is1.rest;

import itmo.is1.cache.JpaCacheStatistics;
import itmo.is1.security.Secured;
import itmo.is1.service.ApiException;
import itmo.is1.service.PersonService;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

@RequestScoped
@Secured
@Path("/cache/statistics")
@Produces(MediaType.APPLICATION_JSON)
public class CacheResource {
    @Inject
    JpaCacheStatistics statistics;

    @Inject
    PersonService persons;

    @GET
    public JpaCacheStatistics.Snapshot get() {
        requireAdmin();
        return statistics.snapshot();
    }

    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    public JpaCacheStatistics.Snapshot setLogging(LoggingRequest request) {
        requireAdmin();
        if (request == null || request.loggingEnabled() == null) {
            throw ApiException.validation("loggingEnabled", "Укажите true или false для loggingEnabled");
        }
        statistics.setLoggingEnabled(request.loggingEnabled());
        return statistics.snapshot();
    }

    private void requireAdmin() {
        if (!persons.isCurrentUserAdmin()) {
            throw ApiException.accessDenied("Настройки статистики кэша доступны администраторам");
        }
    }

    public record LoggingRequest(Boolean loggingEnabled) {
    }
}
