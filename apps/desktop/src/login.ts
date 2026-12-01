(() => {
  const api = flowApi.login;
  const RESEND_SECONDS = 60;
  const $ = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T;

  const form = $<HTMLFormElement>('form');
  const email = $<HTMLInputElement>('email');
  const otp = $<HTMLInputElement>('otp');
  const referral = $<HTMLInputElement>('referral');
  const submit = $<HTMLButtonElement>('submit');
  const label = $('submit-label');
  const resend = $<HTMLButtonElement>('resend');
  const errorEl = $('error');

  let step: 'email' | 'code' = 'email';
  let busy = false;
  let resendAt = 0;
  let timer: number | undefined;

  const showError = (text: string) => {
    errorEl.textContent = text;
    errorEl.hidden = !text;
  };

  const idleLabel = () => (step === 'email' ? 'Continue with email' : 'Verify and sign in');

  function updateResend(): void {
    const left = Math.max(0, Math.ceil((resendAt - Date.now()) / 1000));
    resend.disabled = busy || left > 0;
    resend.textContent = left > 0 ? `Resend code in ${left}s` : 'Resend code';
    if (left <= 0 && timer !== undefined) {
      clearInterval(timer);
      timer = undefined;
    }
  }

  const setBusy = (on: boolean, text?: string) => {
    busy = on;
    submit.disabled = on;
    submit.classList.toggle('busy', on);
    email.disabled = on;
    otp.disabled = on;
    if (text) label.textContent = text;
    updateResend();
  };

  function startCooldown(): void {
    resendAt = Date.now() + RESEND_SECONDS * 1000;
    if (timer !== undefined) clearInterval(timer);
    timer = window.setInterval(updateResend, 500);
    updateResend();
  }

  function goTo(next: 'email' | 'code'): void {
    step = next;
    $('step-email').hidden = next !== 'email';
    $('step-code').hidden = next !== 'code';
    $('title').textContent = next === 'email' ? 'Sign in' : 'Check your email';
    $('subtitle').textContent =
      next === 'email'
        ? 'Enter your email and we will send you a one-time code.'
        : 'Enter the 6-digit code to finish signing in.';
    $('sent-to').textContent = next === 'code' ? `We sent a code to ${email.value.trim()}.` : '';
    label.textContent = idleLabel();
    showError('');
    (next === 'email' ? email : otp).focus();
  }

  async function sendCode(): Promise<boolean> {
    const address = email.value.trim();
    if (!/^\S+@\S+\.\S+$/.test(address)) {
      showError('Enter a valid email address.');
      email.focus();
      return false;
    }
    showError('');
    setBusy(true, 'Sending code');
    try {
      const r = await api.requestOtp({ email: address });
      if (!r.ok) {
        showError(r.error || 'Could not send the code. Try again.');
        return false;
      }
      startCooldown();
      return true;
    } catch {
      showError('Could not send the code. Try again.');
      return false;
    } finally {
      setBusy(false, idleLabel());
    }
  }

  async function verify(): Promise<void> {
    const code = otp.value.replace(/\D/g, '');
    if (code.length !== 6) {
      showError('Enter the 6-digit code from your email.');
      otp.focus();
      return;
    }
    showError('');
    setBusy(true, 'Signing in');
    try {
      const r = await api.verifyOtp({
        email: email.value.trim(),
        otp: code,
        referralCode: referral.value.trim() || undefined,
      });
      if (r.ok) {
        label.textContent = 'Signed in';
        return; // The main process closes this window.
      }
      showError(r.error || 'Could not sign in. Try again.');
      otp.value = '';
    } catch {
      showError('Could not sign in. Try again.');
    }
    setBusy(false, idleLabel());
    otp.focus();
  }

  form.addEventListener('submit', (e) => {
    e.preventDefault();
    if (busy) return;
    if (step === 'email') {
      void sendCode().then((ok) => {
        if (ok) goTo('code');
      });
    } else {
      void verify();
    }
  });

  // Digits only, up to six. Pasting "123 456" works. The sixth digit submits.
  otp.addEventListener('input', () => {
    const digits = otp.value.replace(/\D/g, '').slice(0, 6);
    if (otp.value !== digits) otp.value = digits;
    if (digits.length === 6 && !busy) void verify();
  });

  resend.addEventListener('click', () => {
    if (busy || resend.disabled) return;
    void sendCode().then((ok) => {
      if (ok) {
        otp.value = '';
        otp.focus();
      }
    });
  });

  $('change').addEventListener('click', () => {
    if (busy) return;
    otp.value = '';
    resendAt = 0;
    updateResend();
    goTo('email');
  });

  email.focus();
})();
