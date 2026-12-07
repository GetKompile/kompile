package ai.kompile.app.web.controllers;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * Companion controller that serves declarative {@code domainProxy.routes} defined in a
 * vertical spin's {@link ai.kompile.cli.common.ProductChatPolicy} without weakening the
 * strict static routes of {@link ProductDomainProxyController}.
 */
@RestController
@RequestMapping(ProductDomainProxyController.BASE + "/{runtimeId}")
public class ProductDeclarativeDomainProxyController {
    private final ProductDomainProxyController delegate;

    public ProductDeclarativeDomainProxyController(ProductDomainProxyController delegate) {
        this.delegate = delegate;
    }

    @RequestMapping(value = "/api/**",
            method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH,
                    RequestMethod.DELETE, RequestMethod.HEAD, RequestMethod.OPTIONS, RequestMethod.TRACE})
    public ResponseEntity<byte[]> proxy(@PathVariable("runtimeId") String runtimeId, HttpServletRequest request) {
        return delegate.proxyDeclarative(runtimeId, request);
    }
}
