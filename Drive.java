package com.camnvr.app;

import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.common.api.Scope;
import java.util.Collections;

final class Drive {
    private Drive() { }
    /** drive.file: the app can only see files and folders that it created itself. */
    static AuthorizationRequest request() {
        return AuthorizationRequest.builder()
                .setRequestedScopes(Collections.singletonList(new Scope("https://www.googleapis.com/auth/drive.file")))
                .build();
    }
}
