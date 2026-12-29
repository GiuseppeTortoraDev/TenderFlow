import { TestBed } from '@angular/core/testing';
import { HttpClient, provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { AuthComponent } from '../components/auth/auth.component';
import { AuthService } from '../services/auth.service';
import { authInterceptor } from './auth.interceptor';

describe('authInterceptor', () => {
  let http: HttpClient;
  let backend: HttpTestingController;
  let auth: AuthService;

  beforeEach(() => {
    localStorage.setItem('jwt_token', 'vecchio');
    localStorage.setItem(
      'tenderflow_user',
      JSON.stringify({ token: 'vecchio', email: 'a@b.it', fullName: 'A', role: 'BUYER' })
    );
    TestBed.configureTestingModule({
      imports: [AuthComponent],
      providers: [provideHttpClient(withInterceptors([authInterceptor])), provideHttpClientTesting()]
    });
    http = TestBed.inject(HttpClient);
    backend = TestBed.inject(HttpTestingController);
    auth = TestBed.inject(AuthService);
  });

  afterEach(() => {
    localStorage.removeItem('jwt_token');
    localStorage.removeItem('tenderflow_user');
  });

  function failWith(status: number): void {
    backend.expectOne('api/tenders').flush(null, { status, statusText: 'Errore' });
  }

  it('chiude la sessione e avvisa l\'utente quando il token è rifiutato', async () => {
    http.get('api/tenders').subscribe({ error: () => undefined });
    failWith(401);

    expect(auth.isAuthenticated()).toBe(false);
    expect(localStorage.getItem('jwt_token')).toBeNull();

    const fixture = TestBed.createComponent(AuthComponent);
    await fixture.whenStable();
    expect(fixture.nativeElement.textContent).toContain('Sessione scaduta');
  });

  it('mantiene la sessione per gli altri errori', () => {
    http.get('api/tenders').subscribe({ error: () => undefined });
    failWith(403);

    expect(auth.isAuthenticated()).toBe(true);
  });

  it('non chiude una sessione nuova per un 401 del vecchio token', () => {
    http.get('api/tenders').subscribe({ error: () => undefined });
    localStorage.setItem('jwt_token', 'nuovo');
    failWith(401);

    expect(auth.isAuthenticated()).toBe(true);
  });
});
