package ro.ppc.filegrid.security;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.config.FileGridProperties;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultUserSeederTest {

    private final UserService users = mock(UserService.class);

    private DefaultUserSeeder seeder(String spec) {
        FileGridProperties props = mock(FileGridProperties.class);
        when(props.security()).thenReturn(new FileGridProperties.Security("admin", "x", "j", "k", null, null));
        return new DefaultUserSeeder(users, props, spec);
    }

    @Test
    void createsEveryListedUserWithItsRole() {
        seeder("denis:FIELD:pw-denis-123,lucas:dispatch:pw-lucas-456").seed();
        verify(users).create("denis", "pw-denis-123", "FIELD", "system", "admin");
        verify(users).create("lucas", "pw-lucas-456", "DISPATCH", "system", "admin");
    }

    @Test
    void passwordMayContainColons() {
        seeder("denis:FIELD:a:b:c-1234").seed();
        verify(users).create("denis", "a:b:c-1234", "FIELD", "system", "admin");
    }

    @Test
    void emptySpecDoesNothing() {
        seeder("").seed();
        seeder("  ,  ").seed();
        verify(users, never()).create(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void malformedEntriesAreSkippedAndTheRestStillCreated() {
        seeder("broken,denis:FIELD:pw-denis-123").seed();
        verify(users, times(1)).create(anyString(), anyString(), anyString(), anyString(), any());
        verify(users).create(eq("denis"), eq("pw-denis-123"), eq("FIELD"), eq("system"), eq("admin"));
    }

    @Test
    void anExistingUserIsLeftAloneAndDoesNotStopTheOthers() {
        when(users.create(eq("denis"), anyString(), anyString(), anyString(), any()))
                .thenThrow(new ApiException(HttpStatus.CONFLICT, "USER_EXISTS", "exists"));
        seeder("denis:FIELD:pw-denis-123,lucas:DISPATCH:pw-lucas-456").seed();
        verify(users).create(eq("lucas"), eq("pw-lucas-456"), eq("DISPATCH"), eq("system"), eq("admin"));
    }

    @Test
    void aRejectedPasswordIsNotFatal() {
        when(users.create(anyString(), anyString(), anyString(), anyString(), any()))
                .thenThrow(new ApiException(HttpStatus.BAD_REQUEST, "WEAK_PASSWORD", "Password must be at least 8 characters"));
        seeder("denis:FIELD:short").seed();   // must not throw
    }
}
