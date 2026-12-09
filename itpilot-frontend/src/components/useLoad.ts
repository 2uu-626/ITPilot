import { useEffect, useState } from 'react';
import { errorMessage } from '../services/api';

export function useLoad<T>(load: () => Promise<T>) {
  const [state, setState] = useState<{ data?: T; loading: boolean; error?: string }>({ loading: true });
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    let current = true;
    setState({ loading: true });
    load().then(data => {
      if (current) setState({ data, loading: false });
    }).catch(error => {
      if (current) setState({ error: errorMessage(error), loading: false });
    });
    return () => { current = false; };
  }, [load, attempt]);
  return { ...state, refresh: () => setAttempt(value => value + 1) };
}
