import { HttpErrorResponse, HttpInterceptorFn } from '@angular/common/http';
import { inject } from '@angular/core';
import { catchError, throwError } from 'rxjs';
import { AuthService } from '../services/auth.service';

export const authInterceptor: HttpInterceptorFn = (req, next) => {
  const token = localStorage.getItem('jwt_token');

  if (token && !req.url.includes('/api/auth')) {
    const authService = inject(AuthService);
    const authReq = req.clone({
      setHeaders: {
        Authorization: `Bearer ${token}`
      }
    });
    return next(authReq).pipe(
      catchError((err: HttpErrorResponse) => {
        // Ignora i 401 di richieste partite con un token già sostituito da un nuovo login
        if (err.status === 401 && localStorage.getItem('jwt_token') === token) {
          authService.expireSession();
        }
        return throwError(() => err);
      })
    );
  }

  return next(req);
};
