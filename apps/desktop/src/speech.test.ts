import { describe, expect, it } from 'vitest';
import { splitForSpeech } from './speech';

describe('splitForSpeech', () => {
  it('keeps short text as one piece', () => {
    expect(splitForSpeech('Hello there. How are you?')).toEqual(['Hello there. How are you?']);
  });

  it('splits long text at sentence ends and stays under the limit', () => {
    const sentence = 'This is a sentence that is fairly long. ';
    const chunks = splitForSpeech(sentence.repeat(60), 300);
    expect(chunks.length).toBeGreaterThan(1);
    for (const chunk of chunks) {
      expect(chunk.length).toBeLessThanOrEqual(300);
      expect(chunk.endsWith('.')).toBe(true);
    }
  });

  it('cuts a very long sentence without losing words', () => {
    const text = Array.from({ length: 200 }, (_, i) => `word${i}`).join(' ');
    const chunks = splitForSpeech(text, 100);
    expect(chunks.every((c) => c.length <= 100)).toBe(true);
    expect(chunks.join(' ').split(/\s+/)).toEqual(text.split(' '));
  });
});
