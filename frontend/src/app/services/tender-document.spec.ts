import { TestBed } from '@angular/core/testing';
import { provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { authInterceptor } from '../interceptors/auth.interceptor';
import { TenderService } from './tender.service';

describe('TenderService.downloadDocument', () => {
  afterEach(() => localStorage.removeItem('jwt_token'));

  it('invia il token JWT nella richiesta del PDF', () => {
    localStorage.setItem('jwt_token', 'abc');
    TestBed.configureTestingModule({
      providers: [provideHttpClient(withInterceptors([authInterceptor])), provideHttpClientTesting()]
    });
    const http = TestBed.inject(HttpTestingController);
    TestBed.inject(TenderService).downloadDocument(7).subscribe();
    const req = http.expectOne('api/tenders/7/document');
    expect(req.request.headers.get('Authorization')).toBe('Bearer abc');
    req.flush(new Blob(['%PDF-']));
    http.verify();
  });
});
