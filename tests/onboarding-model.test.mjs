import test from 'node:test';
import assert from 'node:assert/strict';
import {needsOnboarding, nextStep, onboardingSteps, permissionLine, previousStep, readVisibility, stepLabel} from '../src/core/onboarding-model.mjs';

test('the onboarding shows only the steps this device can ask', () => {
  assert.deepEqual(onboardingSteps(), ['welcome', 'alias', 'how']);
  assert.deepEqual(onboardingSteps({nearby: true, notifications: true, visibility: true, alwaysOn: true}),
    ['welcome', 'alias', 'how', 'permissions', 'visibility']);
  assert.deepEqual(onboardingSteps({alwaysOn: true}), ['welcome', 'alias', 'how', 'visibility']);
});

test('the flow ends on the radar and counts its own steps', () => {
  const steps = onboardingSteps({nearby: true, visibility: true});
  assert.equal(nextStep('welcome', steps), 'alias');
  assert.equal(nextStep('visibility', steps), 'radar');
  assert.equal(previousStep('welcome', steps), '');
  assert.equal(previousStep('how', steps), 'alias');
  assert.equal(stepLabel('alias', steps), 'Paso 2 de 5');
});

test('people who already set an alias and answered Always On are not sent through it again', () => {
  assert.equal(needsOnboarding({stored: 'done', alias: 'Sin alias'}), false);
  assert.equal(needsOnboarding({alias: 'Sin alias'}), true);
  assert.equal(needsOnboarding({alias: 'Ana', alwaysOnSupported: true, alwaysOnDecided: false}), true);
  assert.equal(needsOnboarding({alias: 'Ana', alwaysOnSupported: true, alwaysOnDecided: true}), false);
  assert.equal(needsOnboarding({alias: 'Ana'}), false);
});

test('visibility defaults to nearby and permission lines say what happens without them', () => {
  assert.equal(readVisibility(null), 'nearby');
  assert.equal(readVisibility('contacts'), 'contacts');
  assert.match(permissionLine('nearby', 'denied'), /Wi-Fi/);
  assert.match(permissionLine('notifications', 'denied'), /al abrir WESH/);
});
